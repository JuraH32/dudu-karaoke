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
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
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
import android.widget.FrameLayout;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ViewFlipper;
import com.dudu.karaokelab.audio.EngineConfig;
import com.dudu.karaokelab.audio.JavaAudioEngine;
import com.dudu.karaokelab.audio.MusicSessionDucker;
import com.dudu.karaokelab.audio.NativeAudioEngine;
import com.dudu.karaokelab.audio.PlaybackCaptureBridge;
import com.dudu.karaokelab.audio.SweepRunner;
import com.dudu.karaokelab.audio.VocalRemoverSession;
import com.dudu.karaokelab.diag.AudioDiagnostics;
import com.dudu.karaokelab.dsp.DspSnapshot;
import com.dudu.karaokelab.dsp.SyuDspClient;
import com.dudu.karaokelab.mode.CarKaraokeModeManager;
import com.dudu.karaokelab.mode.LowLatencyHalEnabler;
import com.dudu.karaokelab.ui.CorrelogramView;
import com.dudu.karaokelab.ui.DecompositionBarView;
import com.dudu.karaokelab.ui.FloatingKaraokeOverlay;
import com.dudu.karaokelab.ui.UiKit;
import com.dudu.karaokelab.ui.VuMeterView;
import com.dudu.karaokelab.usb.UsbAudioHelper;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends Activity implements SyuDspClient.Listener, KaraokeService.ActionListener {
    private static final String TAG = "KaraokeLabUI";
    private static final int REQ_PERMISSIONS = 42;
    private static final int REQ_MEDIA_PROJECTION = 43;
    private static final int REQ_VR_PROJECTION = 44;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private UsbAudioHelper usbHelper;
    private SyuDspClient dspClient;
    private CarKaraokeModeManager carMode;
    private JavaAudioEngine javaEngine;
    private SweepRunner sweepRunner;

    private final EngineConfig activeConfig = new EngineConfig();
    private UsbDevice selectedUsbDevice;
    private UsbDevice selectedUsbDevice2;
    private final List<UsbDevice> usbAudioDevices = new ArrayList<>();
    private final List<UsbDevice> usbAudioDevices2 = new ArrayList<>();
    private boolean mic2Enabled = true;
    private float mic2GainDb = 0f;
    private float outputPanLr = 0f; // -1=L, 0=C, +1=R
    private boolean suppressUsb2Spinner = false;
    private volatile boolean engineOpen = false;
    private boolean karaokeOn = false;
    private volatile boolean desiredKaraokeOn = false;
    private boolean activityResumed = false;
    private boolean pendingAutorunKaraokeOn = false;
    private boolean sweepActive = false;
    private boolean recoveringDisconnect = false;
    private volatile boolean suppressRtErrUntilReopen = false;
    private boolean resumeOnUsbAttach = false;
    private boolean suppressQuickSpinner = false;
    private boolean syncingSliders = false;
    private double lastMeasuredRtMs = -1.0;

    // Serialized engine open/close executor + monotonic generation guard (prevents USB fd races & stale state flips)
    private final ExecutorService engineExec = Executors.newSingleThreadExecutor(r -> new Thread(r, "EngineOpener"));
    private final AtomicInteger openGeneration = new AtomicInteger(0);

    // Vocal DSP state (defaults = "Car Karaoke" preset, dry/zero-echo tuned for 2 wireless mics over car music)
    private boolean bypassVocalDsp = false;
    private MusicSessionDucker musicDucker;
    private float spotifyLevelPct = 55f; // ducks Spotify/YouTube via per-session DynamicsProcessing (-11.2 dB default)
    private float micGainDb = 0f;
    private float masterGainDb = 0f;
    private float dryGainDb = 0f;
    private float reverbWet = 0.0f;
    private float reverbRoom = 0.25f;
    private float slapbackWet = 0.0f;
    private float slapDelayMs = 95.0f;
    private float slapFeedback = 0.18f;
    private float hpfHz = 170f;
    private float gateThrDb = -26f;      // Spotify Mix ON adds +4 dB -> opens at -22 dBFS (idle music bleed stays shut)
    private boolean gateEnabled = true;
    private float eqPresDb = 0.0f;       // no presence boost: it added open-mic loop gain right in the tweeter howl band
    private float eqAirDb = 0f;
    private boolean compEnabled = true;
    private float compThrDb = -22f;
    private float compRatio = 3.2f;
    private float compMakeupDb = 0f;     // 0 dB default: Spotify slider handles balance without adding feedback loop gain
    private boolean musicFriendly = true;
    private boolean howlGuardOn = true;
    private int activePresetIdx = 1; // 0=Clean, 1=Car Karaoke, 2=Hall Echo, 3=Echo Mask

    // Car anti-feedback A/B state (0 added latency; persisted; pushed via nativeSetAntiFeedbackParams)
    private static final String UI_PREFS = "dudu_simple_ui";
    private static final String CAL_PREFS = "dudu_calibrated_cfg";
    private boolean sweepAutoApplyBest = false;
    private TextView calibrateStatusTv;
    private static final float CABIN_LPF_HZ = 7000f;
    /** Noise-gate threshold (dB) as set by the user: Music Reject pills, Advanced slider or a tapped preset. */
    private static final String PREF_GATE_THR = "gate_thr_db";
    private static final int REJECT_LOW_DB = -32, REJECT_MED_DB = -26, REJECT_HIGH_DB = -20;
    private int afShiftHzSel = 4;          // 0 = OFF, else +2 / +4 / +6 Hz
    private boolean afSplit = true;        // true = split band (>1.1 kHz only), false = full band
    private boolean afsEnabled = true;     // auto dynamic notch bank
    private boolean cabinLpfOn = true;     // 7 kHz cabin low-pass
    private boolean polarityInvert = false;
    private final List<LinearLayout> afShiftSegs = new ArrayList<>();
    private final List<Button> afSplitBtns = new ArrayList<>();
    private final List<Button> afsBtns = new ArrayList<>();
    private final List<Button> lpfBtns = new ArrayList<>();
    private final List<Button> polBtns = new ArrayList<>();
    private final List<TextView> afsStatusTvs = new ArrayList<>();
    private String lastAfsStatus = "0 notches";
    private long lastAfsPollNs = 0;
    private long lastStatusPillNs = 0;

    // Simple (default) vs Advanced view
    private boolean advancedMode = false;
    private View simpleView;
    private View advancedView;
    private Button modeToggleBtn;
    private Button overlayBtn;
    private Button headerHalBtn;
    private Button panicBtn;
    private TextView statusPillTv;
    private Button simpleKaraokeBtn;
    private Button simpleUsbBanner;
    private Button simpleHowlBanner;
    private VuMeterView simpleVu;
    private TextView simpleGateTv;
    private TextView simpleAfsTv;
    private TextView simpleAfSummaryTv;
    private LinearLayout simpleAfBody;
    private boolean simpleAfExpanded = false;
    private final Button[] fxBtns = new Button[3];
    private LinearLayout musicRejectSeg;
    private LinearLayout simpleMic2Row;
    private SeekBar simpleMicSb, simpleMic2Sb, simpleMusicSb, simpleEchoSb, advMicSb, advMic2Sb, advSpotifySb;
    private LinearLayout simpleSpeakerZoneWrap;
    private LinearLayout simpleSpeakerZoneSeg;
    private LinearLayout advSpeakerZoneSeg;
    private LinearLayout advPanSeg;
    private static final Set<String> ENGINEERING_AUTORUNS = new HashSet<>(Arrays.asList(
        "sweep_full", "sweep_quick", "single", "repair_speakers", "test_car_mode", "usb_perm", "usb_e2", "usb_e3", "advanced"));

    // Tester settings
    private double speakerMicDistM = 1.0;
    private double cabinTempC = 22.0;
    private float testTxGainDb = -14.0f;
    private int testSignalType = 0;
    private int testChanMask = 3;
    private int fmKtvFreq100 = 8800; // 88.00 MHz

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
    private TextView liveDoctorTv;
    private TextView carModeStatusTv;
    private Button carModeToggleBtn;
    private Button fastMixerBtn;
    // Laptop-free 4 ms all-i2s HAL (audio_pcm.xml bind mount via loopback ADB)
    private Button halBtn;
    private Button halAutoBootBtn;
    private Button halFirewallBtn;
    private TextView halDiagTv;
    private volatile boolean halBusy = false;
    private Button musicCaptureBtn;
    private PlaybackCaptureBridge musicBridge;
    private boolean musicCaptureStarting = false;
    private long lastMusicUiNs = 0;
    // Live vocal removal (separate 48 kHz replay path; never touches the F1 mic path)
    private VocalRemoverSession vocalRemover;
    private float vocalRemovalPct = 0f; // 0 = OFF
    private boolean vrProjectionPending = false;
    private boolean vrPendingProjectionOnResume = false;
    private boolean vrProjectionResultReceived = false;
    private boolean vrRootForeground = false; // foreground service requested for root capture replay
    private boolean vrWasLiveOrActive = false;
    private SeekBar simpleVrSb;
    private TextView simpleVrStatusTv;
    private TextView vrDiagTv;
    private long lastVrUiNs = 0;
    private final Runnable vrStopDebounce = () -> {
        if (vocalRemovalPct <= 0f && vocalRemover != null && vocalRemover.isRunning()) {
            vocalRemover.stop("slider 0%");
        }
    };
    private final Runnable vrProjectionGraceCheck = () -> {
        if (activityResumed && vrProjectionPending && !vrProjectionResultReceived && !KaraokeService.isProjectionForeground()) {
            Log.w("DUDU_VR", "Clearing stale vrProjectionPending after onResume grace period");
            vrProjectionPending = false;
            if (vocalRemover == null || !vocalRemover.isRunning()) {
                setVocalRemovalSliderSilently(0f);
            }
            updateVocalRemovalUi();
        }
    };
    private volatile boolean fastMixerWatcherActive = false;
    private final Runnable vrFastMixerCheck = () -> {
        if (isFinishing() || sweepActive || halBusy || recoveringDisconnect || fastMixerWatcherActive) return;
        if (!karaokeOn || !desiredKaraokeOn || !engineOpen) return;
        if (activeConfig.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX) return;
        if (activeConfig.perfMode != EngineConfig.PERF_LOW_LATENCY) return;
        String tel = (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST)
            ? javaEngine.getTelemetryJson() : NativeAudioEngine.nativeGetTelemetryJson();
        Boolean fast = CarKaraokeModeManager.isFastMixerGranted(tel);
        if (!Boolean.TRUE.equals(fast)) {
            Log.w(TAG, "FastMixer (F1) lost after Vocal Removal transition (fast=" + fast + ") — reopening engine");
            applyActiveEngineAsync(desiredKaraokeOn);
        }
    };
    private VuMeterView vuMeterView;
    private TextView liveGateHowlTv;
    private Button musicFriendlyBtn;
    private Button bypassDspBtn;
    private Button compToggleBtn;
    private final Button[] presetBtns = new Button[4];
    private Spinner quickEngineSpinner;
    private final List<EngineConfig> quickConfigs = new ArrayList<>();
    private final List<String> quickLabels = new ArrayList<>();
    private TextView akMicGainLabel;
    private TextView usbHwGainLabel;
    private Button usbBoostBtn;
    private SeekBar usbHwGainSb;
    private SeekBar revWetSb, slapWetSb, slapDelaySb, hpfSb, gateSb, eqPresSb, eqAirSb;

    // Tab 2: Lab
    private Spinner inDeviceSpinner;
    private Spinner outDeviceSpinner;
    private Spinner usbDeviceSpinner;
    private Spinner usbDevice2Spinner;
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

    // Tab 4: Diagnostics & HW Paths
    private TextView diagChipsTv;
    private TextView diagDspTv;
    private TextView fmFreqTv;
    private TextView diagBodyTv;
    private JSONObject lastDiagJson;

    // Meters loop (20 floats from JNI + 4 floats for optional Mic 2)
    private final float[] meterBuf = new float[20];
    private final float[] meter2Buf = new float[4];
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
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (granted && dev != null) {
                    if (selectedUsbDevice != null && !dev.getDeviceName().equals(selectedUsbDevice.getDeviceName())) {
                        selectedUsbDevice2 = dev;
                        mic2Enabled = true;
                        toast("Mic 2 USB permission granted!");
                        refreshDevicesAndUsb();
                        refreshDiagnostics();
                        if (isUsbBackend() && engineOpen && !sweepActive) {
                            applyActiveEngineAsync(desiredKaraokeOn);
                        }
                        return;
                    }
                    selectedUsbDevice = dev;
                    usbHelper.setPreferredDevice(dev);
                }
                toast(granted ? "USB Audio permission granted!" : "USB Audio permission denied");
                refreshDevicesAndUsb();
                refreshDiagnostics();
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(act)) {
                UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                mainHandler.postDelayed(() -> {
                    if (dev != null && UsbAudioHelper.isUsbAudioDevice(dev)
                        && selectedUsbDevice != null && !dev.getDeviceName().equals(selectedUsbDevice.getDeviceName())) {
                        selectedUsbDevice2 = dev;
                        mic2Enabled = true;
                        refreshDevicesAndUsb();
                        refreshDiagnostics();
                        String nm = dev.getProductName() != null ? dev.getProductName() : UsbAudioHelper.deviceKey(dev);
                        if (!usbHelper.hasPermission(dev)) {
                            toast("2nd USB mic detected (" + nm + ") — requesting permission");
                            usbHelper.requestPermission(dev);
                        } else if (isUsbBackend() && !sweepActive && engineOpen) {
                            toast("2nd USB mic added (" + nm + ") — enabling Dual Mic...");
                            applyActiveEngineAsync(desiredKaraokeOn);
                        } else {
                            toast("2nd USB mic ready: " + nm);
                        }
                        return;
                    }
                    refreshDevicesAndUsb();
                    refreshDiagnostics();
                    // P0-7: Auto-reclaim & resume if our remembered USB mic re-attached after ACC wake!
                    if (dev != null && (karaokeOn || resumeOnUsbAttach) && !sweepActive
                        && isUsbBackend()
                        && usbHelper.hasPermission(dev)) {
                        resumeOnUsbAttach = false;
                        selectedUsbDevice = dev;
                        desiredKaraokeOn = true;
                        toast("USB mic re-attached — resuming karaoke...");
                        applyActiveEngineAsync(true);
                    }
                }, 400);
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(act)) {
                UsbDevice detached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (detached != null && selectedUsbDevice2 != null
                    && detached.getDeviceName().equals(selectedUsbDevice2.getDeviceName())) {
                    selectedUsbDevice2 = null;
                    usbHelper.releaseSecondary(false);
                    pushVocalParams();
                    toast("Mic 2 unplugged — Mic 1 continues uninterrupted");
                    mainHandler.postDelayed(() -> {
                        refreshDevicesAndUsb();
                        refreshDiagnostics();
                    }, 300);
                    return;
                }
                if (isUsbBackend()) {
                    resumeOnUsbAttach = karaokeOn;
                    karaokeOn = false;
                    desiredKaraokeOn = false;
                    recoveringDisconnect = false;
                    suppressRtErrUntilReopen = false;
                    applySpotifyDuck(false);
                    syncVocalRemoverMusicLevel();
                    exitCarModeIfActive();
                    KaraokeService.stop(MainActivity.this);
                    releaseWakeLockIfHeld();
                    stopAndCloseAllEnginesAsync();
                    updateKaraokeUi();
                    toast("USB mic unplugged (will auto-resume when replugged)");
                }
                mainHandler.postDelayed(() -> {
                    refreshDevicesAndUsb();
                    refreshDiagnostics();
                }, 300);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        usbHelper = new UsbAudioHelper(this);
        dspClient = new SyuDspClient(this, this);
        carMode = new CarKaraokeModeManager(this, dspClient, (active, summary) ->
            mainHandler.post(this::refreshCarModeUi));
        javaEngine = new JavaAudioEngine(this);
        sweepRunner = new SweepRunner(this, usbHelper, dspClient, javaEngine);
        KaraokeService.setActionListener(this);
        musicBridge = new PlaybackCaptureBridge(this);
        musicBridge.setListener((running, reason) -> {
            if (!running) {
                if (!isVocalRemovalProjectionBusy()) KaraokeService.stopProjection(this);
                if (!isFinishing()) toast("Music capture stopped: " + reason);
            }
            updateMusicCaptureUi();
        });
        // Never leave Spotify / YouTube muted after a crash: restore any journaled AppOps mute first.
        VocalRemoverSession.recoverPendingMuteRestoreAsync(this);
        if (musicDucker == null) {
            musicDucker = new MusicSessionDucker(this);
            musicDucker.register();
        }
        vocalRemover = VocalRemoverSession.get(this);
        vocalRemover.setDucker(musicDucker);
        vocalRemover.setListener((running, status) -> {
            if (running && vocalRemover.isRootCaptureLive()) {
                vrRootForeground = true;
            }
            if (!running) {
                if (vrRootForeground) {
                    vrRootForeground = false;
                    KaraokeService.stopMediaReplay(this);
                }
                mainHandler.removeCallbacks(vrStopDebounce);
                if (!vrProjectionPending && (musicBridge == null || !musicBridge.isRunning())) {
                    KaraokeService.stopProjection(this);
                }
                if (status.startsWith("ERROR") && !isFinishing()) toastLong("Vocal Removal " + status);
            }
            boolean nowLiveOrActive = running && (vocalRemover.isRootCaptureLive() || status.startsWith("ACTIVE"));
            boolean shouldCheckF1 = false;
            if (nowLiveOrActive && !vrWasLiveOrActive) {
                vrWasLiveOrActive = true;
                shouldCheckF1 = true;
            } else if (!running && vrWasLiveOrActive) {
                vrWasLiveOrActive = false;
                shouldCheckF1 = true;
            }
            if (shouldCheckF1 && karaokeOn && desiredKaraokeOn) {
                mainHandler.removeCallbacks(vrFastMixerCheck);
                mainHandler.postDelayed(vrFastMixerCheck, 400);
            }
            updateVocalRemovalUi();
        });
        vocalRemover.setRootUnavailableListener(why -> {
            Log.w("DUDU_VR", "Root capture unavailable (" + why + "), falling back to MediaProjection");
            if (vrRootForeground) {
                vrRootForeground = false;
                KaraokeService.stopMediaReplay(this);
            }
            if (isFinishing() || isDestroyed() || vocalRemovalPct <= 0f || vocalRemover.isRunning()) return;
            if (!activityResumed) {
                vrPendingProjectionOnResume = true;
                updateVocalRemovalUi();
                return;
            }
            requestVocalRemovalProjection();
        });
        if (vocalRemover.isRunning()) {
            vocalRemovalPct = vocalRemover.getPct(); // activity re-created
            vrRootForeground = vocalRemover.isRootCaptureLive();
            vrWasLiveOrActive = vocalRemover.isRootCaptureLive() || vocalRemover.getStatus().startsWith("ACTIVE");
        }

        // Read native AudioManager rate & burst so OpenSL & AAudio match HAL period!
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            activeConfig.nativeRate = parseIntProp(am, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE, 48000);
            activeConfig.nativeBurst = parseIntProp(am, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER, 192);
        }
        if (!AudioDiagnostics.hasMediaAAudioService()) {
            activeConfig.mmapPolicy = EngineConfig.MMAP_NEVER;
        }

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KaraokeLab::Audio");
        }

        String launchAutorun = getIntent() != null ? getIntent().getStringExtra("autorun") : null;
        pendingAutorunKaraokeOn = "karaoke_on".equals(launchAutorun);
        loadUserPrefs();
        buildUi();
        registerUsbReceiver();
        dspClient.connect();
        ensurePermissions();
        applyVocalPreset(1, false);
        applySavedUserMix();
        pushAntiFeedbackParams();
        KaraokeService.restoreOverlayFromPrefs(this);
        refreshDevicesAndUsb();
        boolean hadCalibrated = loadCalibratedConfig();
        if (!hadCalibrated && selectedUsbDevice != null) {
            activeConfig.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
            updateKaraokeUi();
        }
        if (selectedUsbDevice != null && activeConfig.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO) {
            String ar = getIntent() != null ? getIntent().getStringExtra("autorun") : null;
            if ((ar == null || ar.isEmpty()) && usbHelper.hasPermission(selectedUsbDevice)) {
                mainHandler.postDelayed(() -> {
                    if (!engineOpen && !sweepActive && !fastMixerWatcherActive) {
                        applyActiveEngineAsync(false);
                    }
                }, 400);
            }
        }
        refreshDiagnostics();
        handleUsbIntent(getIntent());
        handleAutorunIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleUsbIntent(intent);
        handleAutorunIntent(intent);
    }

    private void handleAutorunIntent(Intent intent) {
        if (intent == null) return;
        String mode = intent.getStringExtra("autorun");
        if (mode == null || mode.isEmpty()) return;
        intent.removeExtra("autorun");
        if (ENGINEERING_AUTORUNS.contains(mode)) setAdvancedMode(true);
        if ("simple".equals(mode)) {
            setAdvancedMode(false);
        } else if ("advanced".equals(mode)) {
            // already switched above
        } else if ("overlay_on".equals(mode)) {
            // adb shell am start -n com.dudu.karaokelab/.MainActivity --es autorun overlay_on
            mainHandler.postDelayed(() -> setOverlayEnabledFromUi(true), 300);
        } else if ("overlay_off".equals(mode)) {
            mainHandler.postDelayed(() -> setOverlayEnabledFromUi(false), 300);
        } else if ("karaoke_on".equals(mode) || "karaoke_off".equals(mode) || "karaoke_toggle".equals(mode)) {
            // Also used by the floating overlay when MainActivity had been destroyed.
            final String m = mode;
            if ("karaoke_on".equals(m)) pendingAutorunKaraokeOn = true;
            mainHandler.postDelayed(() -> {
                pendingAutorunKaraokeOn = false;
                boolean want = "karaoke_toggle".equals(m) ? !karaokeOn : "karaoke_on".equals(m);
                if (sweepActive) { toast("Wait for latency sweep to finish"); updateKaraokeUi(); return; }
                if (want != karaokeOn) setKaraokeActive(want); else updateKaraokeUi();
            }, 600);
        } else if ("sweep_full".equals(mode)) {
            mainHandler.postDelayed(() -> { selectTab(2); startSweep(true); }, 600);
        } else if ("sweep_quick".equals(mode)) {
            mainHandler.postDelayed(() -> { selectTab(2); startSweep(false); }, 600);
        } else if ("single".equals(mode)) {
            int p = intent.getIntExtra("preset", -1);
            int sr = intent.getIntExtra("rate", 0);
            int fmt = intent.getIntExtra("format", -1);
            boolean cfgChanged = false;
            if (p >= 0) { activeConfig.inputPreset = p; cfgChanged = true; }
            if (sr != 0) { activeConfig.sampleRate = sr; cfgChanged = true; }
            if (fmt >= 0) { activeConfig.format = fmt; cfgChanged = true; }
            if (cfgChanged) stopAndCloseAllEnginesAsync();
            mainHandler.postDelayed(() -> { selectTab(2); runSingleTestAsync(); }, 500);
        } else if ("repair_speakers".equals(mode)) {
            mainHandler.postDelayed(() -> {
                selectTab(3);
                if (dspClient != null && dspClient.isConnected()) {
                    dspClient.restoreAllSpeakersSafe(() -> {
                        toast("All 4 speakers repaired (Balance, Gains, C=68, C=69, TA)!");
                        refreshDiagnostics();
                    });
                }
            }, 900);
        } else if ("test_car_mode".equals(mode)) {
            mainHandler.postDelayed(() -> {
                selectTab(0);
                if (carMode != null) {
                    carMode.enter(this, activePresetIdx, false, () -> {
                        refreshCarModeUi();
                        mainHandler.postDelayed(() -> {
                            carMode.exit(this, this::refreshCarModeUi);
                        }, 1800);
                    });
                }
            }, 900);
        } else if ("usb_perm".equals(mode)) {
            mainHandler.postDelayed(() -> {
                selectTab(1);
                refreshDevicesAndUsb();
                UsbDevice d = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
                if (d == null) {
                    Log.w("DUDU_USB", "No USB audio device found");
                } else if (usbHelper.hasPermission(d)) {
                    Log.i("DUDU_USB", "ALREADY HAS PERM for " + d.getProductName() + " (" + UsbAudioHelper.deviceKey(d) + ")");
                    Log.i("DUDU_USB", usbHelper.buildDiagnosticSummary());
                } else {
                    Log.i("DUDU_USB", "Requesting USB permission for " + d.getProductName() + " (" + UsbAudioHelper.deviceKey(d) + ")");
                    usbHelper.requestPermission(d);
                }
            }, 500);
        } else if ("usb_e2".equals(mode)) {
            // Optional: --ei bursts 1 (explicit, honoured exactly: 1x burst soak) / --ei buffer_frames 480
            final boolean explicitBursts = intent.hasExtra("bursts");
            final int bursts = intent.getIntExtra("bursts", 1);
            final int bufferFrames = Math.max(0, intent.getIntExtra("buffer_frames", 0));
            mainHandler.postDelayed(() -> {
                selectTab(2);
                refreshDevicesAndUsb();
                stopAndCloseAllEnginesAsync();
                activeConfig.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
                activeConfig.bufferBursts = bursts > 0 ? bursts : 1;
                activeConfig.exactBufferBursts = explicitBursts;
                activeConfig.bufferFrames = bufferFrames;
                activeConfig.usbReapInCallback = true;
                activeConfig.sharingMode = EngineConfig.SHARING_SHARED;
                Log.i("DUDU_E2", "autorun usb_e2: bursts=" + activeConfig.bufferBursts + (explicitBursts ? " (explicit)" : " (auto)")
                    + " buffer_frames=" + bufferFrames);
                runSingleTestAsync();
            }, 500);
        } else if ("usb_e3".equals(mode)) {
            // adb shell am start -n com.dudu.karaokelab/.MainActivity --es autorun usb_e3 [--ez karaoke true] [--ef music_gain 0.8]
            final boolean karaoke = intent.getBooleanExtra("karaoke", false);
            final float musicGain = intent.getFloatExtra("music_gain", -1f);
            mainHandler.postDelayed(() -> {
                selectTab(1);
                refreshDevicesAndUsb();
                stopAndCloseAllEnginesAsync();
                activeConfig.backend = EngineConfig.BACKEND_USB_UAC_DUPLEX;
                activeConfig.sampleRate = 48000;
                if (musicGain >= 0f) NativeAudioEngine.nativeSetMusicMixGain(musicGain);
                UsbDevice d = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
                if (d == null) {
                    Log.w("DUDU_E3", "autorun usb_e3: no USB audio device attached");
                    return;
                }
                Log.i("DUDU_E3", "autorun usb_e3: device " + d.getProductName() + " (" + UsbAudioHelper.deviceKey(d)
                    + ") perm=" + usbHelper.hasPermission(d) + " karaoke=" + karaoke);
                if (!usbHelper.hasPermission(d)) {
                    usbHelper.requestPermission(d);
                    Log.w("DUDU_E3", "autorun usb_e3: requested USB permission; re-run after approving");
                    return;
                }
                selectedUsbDevice = d;
                if (karaoke) desiredKaraokeOn = true;
                applyActiveEngineAsync(karaoke, () -> {
                    Log.i("DUDU_E3", "E3 " + (engineOpen ? "RUNNING" : "FAILED") + ": " + activeConfig.shortSummary());
                    Log.i("DUDU_E3", "E3 telemetry: " + NativeAudioEngine.nativeGetTelemetryJson());
                    Log.i("DUDU_E3", "E3 music: " + (musicBridge != null ? musicBridge.statusSummary() : "n/a"));
                });
            }, 500);
        } else if ("enable_hal_4ms".equals(mode)) {
            // adb shell am start -n com.dudu.karaokelab/.MainActivity --es autorun enable_hal_4ms [--ei period 384] [--ez firewall true]
            final int period = intent.getIntExtra("period", LowLatencyHalEnabler.getTargetPeriod(this));
            final boolean fw = intent.hasExtra("firewall")
                ? intent.getBooleanExtra("firewall", false) : LowLatencyHalEnabler.isFirewallEnabled(this);
            mainHandler.postDelayed(() -> runHalEnable(period, fw), 500);
        } else if ("restore_hal_stock".equals(mode)) {
            mainHandler.postDelayed(this::runHalRestore, 500);
        } else if ("ta_rebase".equals(mode)) {
            mainHandler.postDelayed(() -> {
                if (dspClient != null && dspClient.isConnected()) {
                    dspClient.applyRebasedMinLatency(() -> {
                        toast("AK7739 TA rebased (imaging kept) — undo with TA restore");
                        refreshDiagnostics();
                    });
                } else {
                    Log.w("SyuDspClient", "autorun ta_rebase: DSP service not connected");
                }
            }, 900);
        }
    }

    private void handleUsbIntent(Intent intent) {
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice dev = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (dev != null && UsbAudioHelper.isUsbAudioDevice(dev)) {
                if (selectedUsbDevice != null && !dev.getDeviceName().equals(selectedUsbDevice.getDeviceName())) {
                    selectedUsbDevice2 = dev;
                    mic2Enabled = true;
                    refreshDevicesAndUsb();
                    toast("2nd USB Audio attached: " + (dev.getProductName() != null ? dev.getProductName() : UsbAudioHelper.deviceKey(dev)));
                } else {
                    selectedUsbDevice = dev;
                    usbHelper.setPreferredDevice(dev);
                    refreshDevicesAndUsb();
                    toast("USB Audio attached: " + (dev.getProductName() != null ? dev.getProductName() : UsbAudioHelper.deviceKey(dev)));
                }
            }
        }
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

    private void ensurePermissions() {
        List<String> req = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!req.isEmpty()) {
            requestPermissions(req.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            refreshDevicesAndUsb();
            refreshDiagnostics();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        metersActive = true;
        Choreographer.getInstance().postFrameCallback(meterFrameCb);
        refreshHalUi();
        // Returning from "Display over other apps": show the overlay if it was requested and is now permitted.
        KaraokeService.restoreOverlayFromPrefs(this);
        if (!pendingAutorunKaraokeOn || karaokeOn) {
            KaraokeService.syncKaraokeState(karaokeOn);
        }
        updateHeaderCompaction();
        refreshSimpleUsbBanner();
        refreshStatusPill();
        if (vrPendingProjectionOnResume) {
            vrPendingProjectionOnResume = false;
            if (vocalRemovalPct > 0f && vocalRemover != null && !vocalRemover.isRunning() && !vrProjectionPending) {
                requestVocalRemovalProjection();
            }
        } else if (vrProjectionPending) {
            mainHandler.removeCallbacks(vrProjectionGraceCheck);
            mainHandler.postDelayed(vrProjectionGraceCheck, 800);
        }
        updateVocalRemovalUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
        activityResumed = false;
        metersActive = false;
        mainHandler.removeCallbacks(vrProjectionGraceCheck);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateHeaderCompaction();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        activityResumed = false;
        metersActive = false;
        mainHandler.removeCallbacks(vrStopDebounce);
        mainHandler.removeCallbacks(vrProjectionGraceCheck);
        mainHandler.removeCallbacks(vrFastMixerCheck);
        // P0-5: Never tear down live audio if Android is merely rotating/resizing for split-screen;
        // still release Activity-bound receivers/listeners/bindings so nothing leaks.
        if (isChangingConfigurations()) {
            KaraokeService.setActionListener(null);
            mainHandler.removeCallbacksAndMessages(null);
            if (vocalRemover != null) {
                vocalRemover.setListener(null);
                vocalRemover.setRootUnavailableListener(null);
            }
            if (musicDucker != null) musicDucker.unregister();
            if (dspClient != null) dspClient.disconnect();
            try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
            engineExec.shutdown();
            return;
        }

        KaraokeService.setActionListener(null);
        KaraokeService.syncKaraokeState(false); // overlay (if enabled) stays alive; a tap relaunches the app
        if (musicBridge != null) musicBridge.stop("activity destroyed");
        vrProjectionPending = false;
        vrPendingProjectionOnResume = false;
        vrProjectionResultReceived = false;
        vrRootForeground = false;
        if (vocalRemover != null) {
            vocalRemover.setListener(null);
            vocalRemover.setRootUnavailableListener(null);
            // Wait up to 350 ms on the non-daemon AppOps restore thread so swiping away never leaves Spotify muted.
            vocalRemover.stopAndAwaitRestore("activity destroyed", 350);
        }
        KaraokeService.stopMediaReplay(this);
        KaraokeService.stopProjection(this);
        KaraokeService.stop(this);
        if (sweepRunner != null) sweepRunner.cancel();
        fastMixerWatcherActive = false;
        openGeneration.incrementAndGet();
        desiredKaraokeOn = false;
        recoveringDisconnect = false;
        suppressRtErrUntilReopen = false;
        try {
            engineExec.submit(this::closeAllEnginesOnExec).get(400, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
        engineExec.shutdownNow();
        if (musicDucker != null) musicDucker.unregister();
        if (carMode != null) {
            carMode.exit(this, null);
        }
        if (dspClient != null) {
            dspClient.restoreMicPreampGain();
            if (dspClient.isNeutralActive()) dspClient.restoreBackup(null);
            dspClient.disconnect();
        }
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        releaseWakeLockIfHeld();
    }

    // Foreground Service notification callbacks
    @Override public void onServicePanic() { mainHandler.post(this::triggerPanicMute); }
    @Override public void onServiceToggleMute(boolean unmuted) {
        mainHandler.post(() -> setKaraokeActive(unmuted, !unmuted));
    }
    @Override public void onServiceToggleKaraoke() {
        mainHandler.post(() -> {
            if (sweepActive) { toast("Wait for latency sweep to finish"); updateKaraokeUi(); return; }
            setKaraokeActive(!karaokeOn);
            toast(karaokeOn ? "Karaoke ON" : "Karaoke OFF");
        });
    }
    @Override public void onServiceOverlayChanged(boolean showing) { mainHandler.post(this::refreshOverlayBtn); }
    @Override public void onServiceStop() {
        mainHandler.post(() -> stopFromService(false, "notification Stop"));
    }
    @Override public void onServiceTaskRemoved() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopFromService(true, "task removed");
        } else {
            mainHandler.post(() -> stopFromService(true, "task removed"));
        }
    }

    private void stopFromService(boolean keepOverlay, String reason) {
        if (musicBridge != null) musicBridge.stop(reason);
        mainHandler.removeCallbacks(vrStopDebounce);
        mainHandler.removeCallbacks(vrProjectionGraceCheck);
        mainHandler.removeCallbacks(vrFastMixerCheck);
        vrProjectionPending = false;
        vrPendingProjectionOnResume = false;
        vrProjectionResultReceived = false;
        vrRootForeground = false;
        vrWasLiveOrActive = false;
        setVocalRemovalSliderSilently(0f);
        if (vocalRemover != null) vocalRemover.stop(reason);
        KaraokeService.stopMediaReplay(this);
        karaokeOn = false;
        desiredKaraokeOn = false;
        resumeOnUsbAttach = false;
        pendingAutorunKaraokeOn = false;
        recoveringDisconnect = false;
        suppressRtErrUntilReopen = false;
        applySpotifyDuck(false);
        syncVocalRemoverMusicLevel();
        if (!keepOverlay) {
            FloatingKaraokeOverlay.setEnabled(this, false);
            onServiceOverlayChanged(false);
        }
        stopAndCloseAllEnginesAsync();
        exitCarModeIfActive();
        releaseWakeLockIfHeld();
        updateKaraokeUi();
        updateVocalRemovalUi();
    }

    // ==================== UI CONSTRUCTION ====================

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.BG);

        root.addView(buildGlobalHeader());

        FrameLayout content = new FrameLayout(this);
        content.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // ADVANCED: the full 4-tab engineering view (unchanged)
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        body.addView(buildNavRail());

        flipper = new ViewFlipper(this);
        flipper.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        flipper.addView(buildTabLive());
        flipper.addView(buildTabLab());
        flipper.addView(buildTabTester());
        flipper.addView(buildTabDiagnostics());
        body.addView(flipper);
        advancedView = body;

        // SIMPLE (default): big car-friendly on/off, volumes, echo and anti-feedback A/B
        simpleView = buildSimpleView();
        simpleView.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        content.addView(advancedView);
        content.addView(simpleView);
        root.addView(content);
        setContentView(root);
        selectTab(0);
        setAdvancedMode(false); // always start in SIMPLE
    }

    private Button headerButton(String text, int bg, int fg, int widthDp) {
        Button b = UiKit.pillButton(this, text, bg, fg);
        b.setTextSize(13);
        b.setSingleLine(true);
        b.setPadding(UiKit.dp(this, 10), 0, UiKit.dp(this, 10), 0);
        b.setMinHeight(UiKit.dp(this, 48));
        b.setMinimumHeight(UiKit.dp(this, 48));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            widthDp > 0 ? UiKit.dp(this, widthDp) : LinearLayout.LayoutParams.WRAP_CONTENT, UiKit.dp(this, 48));
        lp.leftMargin = UiKit.dp(this, 6);
        b.setLayoutParams(lp);
        return b;
    }

    private boolean isCompactHeader() {
        return getResources().getConfiguration().screenWidthDp < 540;
    }

    private void updateHeaderCompaction() {
        boolean compact = isCompactHeader();
        int padH = UiKit.dp(this, compact ? 7 : 10);
        int gap = UiKit.dp(this, compact ? 4 : 6);
        float btnSp = compact ? 12f : 13f;
        Button[] hdrBtns = { headerHalBtn, overlayBtn, panicBtn, modeToggleBtn };
        for (Button b : hdrBtns) {
            if (b == null) continue;
            b.setTextSize(btnSp);
            b.setPadding(padH, 0, padH, 0);
            if (b.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) b.getLayoutParams()).leftMargin = gap;
            }
        }
        if (headerLatencyBadge != null) {
            headerLatencyBadge.setVisibility((advancedMode && !compact) ? View.VISIBLE : View.GONE);
        }
        if (panicBtn != null) {
            panicBtn.setText((advancedMode && !compact) ? "PANIC MUTE" : "PANIC");
        }
        if (modeToggleBtn != null) {
            modeToggleBtn.setText(advancedMode ? "‹ SIMPLE" : (compact ? "ADV ›" : "ADVANCED ›"));
        }
        refreshOverlayBtn();
        updateHeaderTitle();
    }

    private View buildGlobalHeader() {
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        hdr.setBackgroundColor(UiKit.PANEL);
        int p = UiKit.dp(this, 6);
        hdr.setPadding(UiKit.dp(this, 10), p, UiKit.dp(this, 8), p);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        headerStatusTv = UiKit.label(this, "KARAOKE  ●  IDLE", 17, UiKit.TEXT, true);
        headerStatusTv.setSingleLine(true);
        headerStatusTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        headerEngineTv = UiKit.mono(this, activeConfig.shortSummary() + "  (FGS Split-Screen Ready)", 13, UiKit.SUBTEXT);
        headerEngineTv.setSingleLine(true);
        headerEngineTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        statusPillTv = UiKit.mono(this, "Stock HAL · -- · --", 12, UiKit.TEXT);
        statusPillTv.setSingleLine(true);
        statusPillTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        statusPillTv.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 10));
        statusPillTv.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 2), UiKit.dp(this, 8), UiKit.dp(this, 2));
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        splp.rightMargin = UiKit.dp(this, 4);
        splp.topMargin = UiKit.dp(this, 2);
        statusPillTv.setLayoutParams(splp);
        info.addView(headerStatusTv);
        info.addView(headerEngineTv);
        info.addView(statusPillTv);
        hdr.addView(info);

        // 1-tap "4ms HAL" (Simple view only, hidden once the 4 ms HAL is active)
        headerHalBtn = headerButton("4ms HAL", UiKit.AMBER, UiKit.BG, 0);
        headerHalBtn.setOnClickListener(v -> onEnableHalClicked());
        hdr.addView(headerHalBtn);

        overlayBtn = headerButton("FLOAT", UiKit.PANEL_ALT, UiKit.TEXT, 0);
        overlayBtn.setOnClickListener(v -> setOverlayEnabledFromUi(!isOverlayOn()));
        hdr.addView(overlayBtn);

        headerLatencyBadge = UiKit.mono(this, "  -- ms  ", 18, UiKit.BG);
        headerLatencyBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        headerLatencyBadge.setBackground(UiKit.roundedBg(this, UiKit.SUBTEXT, 0, 10));
        headerLatencyBadge.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
        headerLatencyBadge.setOnClickListener(v -> { selectTab(2); runSingleTestAsync(); });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = UiKit.dp(this, 6);
        headerLatencyBadge.setLayoutParams(blp);
        hdr.addView(headerLatencyBadge);

        panicBtn = headerButton("PANIC", UiKit.RED, 0xFFFFFFFF, 0);
        panicBtn.setOnClickListener(v -> triggerPanicMute());
        hdr.addView(panicBtn);

        modeToggleBtn = headerButton("ADVANCED ›", UiKit.CYAN, UiKit.BG, 0);
        modeToggleBtn.setOnClickListener(v -> setAdvancedMode(!advancedMode));
        hdr.addView(modeToggleBtn);
        updateHeaderCompaction();
        return hdr;
    }

    /** SIMPLE (default) <-> ADVANCED (full 4-tab engineering view). Both share the same live state. */
    private void setAdvancedMode(boolean adv) {
        advancedMode = adv;
        if (advancedView != null) advancedView.setVisibility(adv ? View.VISIBLE : View.GONE);
        if (simpleView != null) simpleView.setVisibility(adv ? View.GONE : View.VISIBLE);
        if (modeToggleBtn != null) {
            modeToggleBtn.setBackground(UiKit.roundedBg(this, adv ? UiKit.PANEL_ALT : UiKit.CYAN, adv ? UiKit.CYAN : 0, 10));
            modeToggleBtn.setTextColor(adv ? UiKit.CYAN : UiKit.BG);
        }
        if (headerEngineTv != null) headerEngineTv.setVisibility(adv ? View.VISIBLE : View.GONE);
        if (statusPillTv != null) statusPillTv.setVisibility(adv ? View.GONE : View.VISIBLE);
        if (adv) {
            if (flipper != null) selectTab(currentTab);
        } else {
            syncVocalSliders();
            refreshAntiFeedbackUi();
            refreshSimpleUsbBanner();
            refreshStatusPill();
        }
        updateHeaderCompaction();
        refreshHalUi();
    }

    private void updateHeaderTitle() {
        if (headerStatusTv == null) return;
        if (advancedMode) {
            headerStatusTv.setText(karaokeOn ? "KARAOKE LAB  ●  LIVE (FGS ACTIVE)"
                : (engineOpen ? "KARAOKE LAB  ●  ENGINE READY" : "KARAOKE LAB  ●  IDLE"));
        } else {
            headerStatusTv.setText(karaokeOn ? "KARAOKE  ●  LIVE"
                : (engineOpen ? "KARAOKE  ●  READY" : "KARAOKE  ●  IDLE"));
        }
        headerStatusTv.setTextColor(karaokeOn ? UiKit.GREEN : UiKit.TEXT);
    }

    // ---------- SIMPLE VIEW ----------

    private View buildSimpleView() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackgroundColor(UiKit.BG);
        int pad = UiKit.dp(this, 10);
        row.setPadding(pad, pad, pad, pad);

        // ----- Left column: big ON/OFF, meters, effects presets -----
        ScrollView lsv = new ScrollView(this);
        lsv.setFillViewport(true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        llp.rightMargin = UiKit.dp(this, 10);
        lsv.setLayoutParams(llp);
        LinearLayout left = UiKit.card(this);
        left.setGravity(Gravity.CENTER_HORIZONTAL);

        simpleKaraokeBtn = new Button(this);
        simpleKaraokeBtn.setAllCaps(false);
        simpleKaraokeBtn.setTextSize(28);
        simpleKaraokeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams kbl = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 136));
        kbl.bottomMargin = UiKit.dp(this, 8);
        simpleKaraokeBtn.setLayoutParams(kbl);
        simpleKaraokeBtn.setOnClickListener(v -> toggleKaraokeMonitor());
        left.addView(simpleKaraokeBtn);

        // Driver-safety cue 1: USB Mic unplugged / missing permission banner with 1-tap Grant USB Perm
        simpleUsbBanner = UiKit.pillButton(this, "USB MIC UNPLUGGED", UiKit.AMBER, UiKit.BG);
        simpleUsbBanner.setTextSize(14);
        LinearLayout.LayoutParams usbLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        usbLp.bottomMargin = UiKit.dp(this, 8);
        simpleUsbBanner.setLayoutParams(usbLp);
        simpleUsbBanner.setVisibility(View.GONE);
        simpleUsbBanner.setOnClickListener(v -> {
            refreshDevicesAndUsb();
            UsbDevice d = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
            if (d != null && !usbHelper.hasPermission(d)) {
                usbHelper.requestPermission(d);
            } else if (d != null && usbHelper.hasPermission(d)) {
                applyActiveEngineAsync(karaokeOn);
            } else {
                toast("Plug a USB mic or USB audio adapter into the head unit");
            }
        });
        left.addView(simpleUsbBanner);

        // Driver-safety cue 2: HOWL MUTED — TAP TO UNMUTE red banner when HowlGuard latches mute
        simpleHowlBanner = UiKit.pillButton(this, "HOWL MUTED — TAP TO UNMUTE", UiKit.RED, 0xFFFFFFFF);
        simpleHowlBanner.setTextSize(15);
        LinearLayout.LayoutParams howlLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 50));
        howlLp.bottomMargin = UiKit.dp(this, 8);
        simpleHowlBanner.setLayoutParams(howlLp);
        simpleHowlBanner.setVisibility(View.GONE);
        simpleHowlBanner.setOnClickListener(v -> {
            NativeAudioEngine.nativeResetHowl();
            simpleHowlBanner.setVisibility(View.GONE);
            toast("Howl guard reset — mic unmuted");
        });
        left.addView(simpleHowlBanner);

        simpleVu = new VuMeterView(this);
        simpleVu.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 52)));
        left.addView(simpleVu);

        simpleGateTv = UiKit.mono(this, "GATE: --  ·  HOWL: OK", 14, UiKit.TEXT);
        simpleGateTv.setPadding(0, UiKit.dp(this, 6), 0, 0);
        left.addView(simpleGateTv);
        simpleAfsTv = UiKit.mono(this, "AFS: 0 notches", 13, UiKit.SUBTEXT);
        simpleAfsTv.setPadding(0, UiKit.dp(this, 2), 0, UiKit.dp(this, 8));
        left.addView(simpleAfsTv);

        TextView fxHdr = UiKit.label(this, "EFFECTS", 13, UiKit.SUBTEXT, true);
        fxHdr.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        left.addView(fxHdr);
        LinearLayout fxRow = new LinearLayout(this);
        fxRow.setOrientation(LinearLayout.HORIZONTAL);
        fxRow.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        String[] fxNames = { "Dry", "Light Room", "Hall" };
        for (int i = 0; i < 3; i++) {
            final int fx = i;
            Button b = UiKit.pillButton(this, fxNames[i], UiKit.PANEL_ALT, UiKit.TEXT);
            b.setTextSize(16);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 1f);
            if (i > 0) lp.leftMargin = UiKit.dp(this, 6);
            lp.topMargin = UiKit.dp(this, 4);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> applyEffectPreset(fx, true));
            fxBtns[i] = b;
            fxRow.addView(b);
        }
        left.addView(fxRow);

        musicRejectSeg = UiKit.segmentedRow(this, "MUSIC REJECT (IDLE GATE)",
            new String[] { "Low", "Med", "High" }, new int[] { REJECT_LOW_DB, REJECT_MED_DB, REJECT_HIGH_DB },
            musicRejectStep(), v -> { setGateThreshold(v); syncVocalSliders(); });
        ((LinearLayout.LayoutParams) musicRejectSeg.getLayoutParams()).topMargin = UiKit.dp(this, 8);
        ((LinearLayout.LayoutParams) musicRejectSeg.getLayoutParams()).bottomMargin = 0;
        left.addView(musicRejectSeg);

        lsv.addView(left);
        row.addView(lsv);

        // ----- Right column: volumes, echo, collapsible anti-feedback A/B -----
        ScrollView rsv = new ScrollView(this);
        rsv.setScrollbarFadingEnabled(false);
        rsv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.25f));
        LinearLayout right = UiKit.card(this);

        LinearLayout micRow = UiKit.sliderRow(this, "Mic Volume", -12f, 24f, 1f, micGainDb, "dB", v -> {
            if (!syncingSliders) { micGainDb = v; pushVocalParams(); saveUserMix(); syncVocalSliders(); }
        });
        simpleMicSb = (SeekBar) micRow.getTag();
        right.addView(micRow);

        simpleMic2Row = UiKit.sliderRow(this, "Mic 2 Volume (USB #2)", -12f, 24f, 1f, mic2GainDb, "dB", v -> {
            if (!syncingSliders) { mic2GainDb = v; pushVocalParams(); saveUserMix(); syncVocalSliders(); }
        });
        simpleMic2Sb = (SeekBar) simpleMic2Row.getTag();
        simpleMic2Row.setVisibility(View.GONE);
        right.addView(simpleMic2Row);

        LinearLayout musRow = UiKit.sliderRow(this, "Music (Spotify) Volume", 10f, 100f, 5f, spotifyLevelPct, "%", v -> {
            if (!syncingSliders) { setSpotifyLevel(v); syncVocalSliders(); }
        });
        simpleMusicSb = (SeekBar) musRow.getTag();
        right.addView(musRow);

        // Live Vocal Removal: update % live during drag, start the capture ONLY on release / step tap!
        LinearLayout vrRow = UiKit.sliderRow(this, "Vocal Removal", 0f, 100f, 5f, vocalRemovalPct, "%",
            v -> { if (!syncingSliders) onVocalRemovalSliderDrag(v); },
            v -> { if (!syncingSliders) onVocalRemovalSliderRelease(v); });
        simpleVrSb = (SeekBar) vrRow.getTag();
        simpleVrStatusTv = UiKit.mono(this, "OFF", 13, UiKit.SUBTEXT);
        simpleVrStatusTv.setSingleLine(true);
        simpleVrStatusTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        simpleVrStatusTv.setPadding(UiKit.dp(this, 6), 0, UiKit.dp(this, 8), 0);
        simpleVrStatusTv.setOnClickListener(v -> {
            if (vocalRemover == null || vocalRemovalPct <= 0f || vocalRemover.isRunning() || vrProjectionPending) return;
            if (vrPendingProjectionOnResume) {
                vrPendingProjectionOnResume = false;
                requestVocalRemovalProjection();
            } else if (vocalRemover.getStatus().startsWith("ERROR")) {
                startVocalRemovalCapture();
            }
        });
        LinearLayout vrTop = (LinearLayout) vrRow.getChildAt(0);
        if (vrTop.getChildAt(0) instanceof TextView) {
            TextView vrTitle = (TextView) vrTop.getChildAt(0);
            vrTitle.setSingleLine(true);
            vrTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        vrTop.addView(simpleVrStatusTv, 1); // right next to the label
        right.addView(vrRow);

        LinearLayout echoRow = UiKit.sliderRow(this, "Echo / Reverb", 0f, 60f, 2f, reverbWet * 100f, "%", v -> {
            if (!syncingSliders) {
                reverbWet = v / 100f;
                if (reverbWet <= 0.001f) slapbackWet = 0f; // 0% = truly dry (no leftover Hall slapback)
                pushVocalParams(); saveUserMix(); syncVocalSliders();
            }
        });
        simpleEchoSb = (SeekBar) echoRow.getTag();
        right.addView(echoRow);

        right.addView(buildAntiFeedbackCard(true));
        rsv.addView(right);
        row.addView(rsv);

        updateKaraokeUi();
        return row;
    }

    /** Compact anti-feedback A/B card (collapsible in Simple mode so all 4 sliders fit above the fold). */
    private View buildAntiFeedbackCard() {
        return buildAntiFeedbackCard(false);
    }

    private View buildAntiFeedbackCard(boolean collapsible) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 10));
        int p = UiKit.dp(this, 10);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = UiKit.dp(this, 4);
        card.setLayoutParams(clp);

        LinearLayout afBody = new LinearLayout(this);
        afBody.setOrientation(LinearLayout.VERTICAL);

        if (collapsible) {
            LinearLayout hdr = new LinearLayout(this);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            hdr.setMinimumHeight(UiKit.dp(this, 48));
            simpleAfSummaryTv = UiKit.label(this, "", 13, UiKit.CYAN, true);
            simpleAfSummaryTv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView chev = UiKit.label(this, "Tune ▾", 13, UiKit.TEXT, true);
            chev.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.BORDER, 8));
            chev.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
            hdr.addView(simpleAfSummaryTv);
            hdr.addView(chev);
            hdr.setOnClickListener(v -> {
                simpleAfExpanded = !simpleAfExpanded;
                if (simpleAfBody != null) simpleAfBody.setVisibility(simpleAfExpanded ? View.VISIBLE : View.GONE);
                chev.setText(simpleAfExpanded ? "Hide ▴" : "Tune ▾");
            });
            card.addView(hdr);
            simpleAfBody = afBody;
            afBody.setVisibility(simpleAfExpanded ? View.VISIBLE : View.GONE);
        } else {
            card.addView(UiKit.label(this, "ANTI-FEEDBACK A/B  (0 ms added latency)", 13, UiKit.CYAN, true));
        }

        LinearLayout seg = UiKit.segmentedRow(this, "Freq Shift",
            new String[] { "OFF", "+2Hz", "+4Hz", "+6Hz" }, new int[] { 0, 2, 4, 6 }, afShiftHzSel, v -> {
                afShiftHzSel = v;
                onAntiFeedbackChanged();
            });
        ((LinearLayout.LayoutParams) seg.getLayoutParams()).topMargin = UiKit.dp(this, 6);
        ((LinearLayout.LayoutParams) seg.getLayoutParams()).bottomMargin = UiKit.dp(this, 4);
        afShiftSegs.add(seg);
        afBody.addView(seg);

        Button splitBtn = afToggleBtn(v -> { afSplit = !afSplit; onAntiFeedbackChanged(); });
        afSplitBtns.add(splitBtn);
        afBody.addView(afRow(splitBtn, null));

        Button afsBtn = afToggleBtn(v -> { afsEnabled = !afsEnabled; onAntiFeedbackChanged(); });
        afsBtns.add(afsBtn);
        Button clearBtn = afToggleBtn(v -> {
            NativeAudioEngine.nativeResetAfsNotches();
            pollAfsStatus(true);
            toast("AFS notches cleared");
        });
        clearBtn.setText("Clear Notches");
        clearBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.AMBER, 8));
        clearBtn.setTextColor(UiKit.AMBER);
        afBody.addView(afRow(afsBtn, clearBtn));

        TextView st = UiKit.mono(this, "AFS: " + lastAfsStatus, 12, UiKit.SUBTEXT);
        st.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 2));
        afsStatusTvs.add(st);
        afBody.addView(st);

        Button lpfBtn = afToggleBtn(v -> { cabinLpfOn = !cabinLpfOn; onAntiFeedbackChanged(); });
        lpfBtns.add(lpfBtn);
        Button polBtn = afToggleBtn(v -> { polarityInvert = !polarityInvert; onAntiFeedbackChanged(); });
        polBtns.add(polBtn);
        afBody.addView(afRow(lpfBtn, polBtn));

        if (collapsible) {
            simpleSpeakerZoneWrap = new LinearLayout(this);
            simpleSpeakerZoneWrap.setOrientation(LinearLayout.VERTICAL);
            simpleSpeakerZoneSeg = UiKit.segmentedRow(this, "Speaker Zone (AK7739 C=53)",
                new String[] { "All", "Rear Focus", "Rear Min" },
                new int[] { SyuDspClient.ZONE_ALL, SyuDspClient.ZONE_REAR_FOCUS, SyuDspClient.ZONE_REAR_MIN_FRONT },
                carMode != null ? carMode.getSpeakerZone() : SyuDspClient.ZONE_ALL,
                this::onSpeakerZoneSelected);
            ((LinearLayout.LayoutParams) simpleSpeakerZoneSeg.getLayoutParams()).topMargin = UiKit.dp(this, 8);
            ((LinearLayout.LayoutParams) simpleSpeakerZoneSeg.getLayoutParams()).bottomMargin = UiKit.dp(this, 2);
            simpleSpeakerZoneWrap.addView(simpleSpeakerZoneSeg);
            TextView zNote = UiKit.mono(this, "Front cut affects music + mic together on 2-ch I2S; auto-restores.", 11, UiKit.SUBTEXT);
            simpleSpeakerZoneWrap.addView(zNote);
            simpleSpeakerZoneWrap.setVisibility((dspClient != null && dspClient.isConnected()) ? View.VISIBLE : View.GONE);
            afBody.addView(simpleSpeakerZoneWrap);
        }

        card.addView(afBody);
        refreshAntiFeedbackUi();
        return card;
    }

    private Button afToggleBtn(View.OnClickListener l) {
        Button b = UiKit.pillButton(this, "", UiKit.PANEL, UiKit.TEXT);
        b.setTextSize(13);
        b.setSingleLine(true);
        b.setPadding(UiKit.dp(this, 6), 0, UiKit.dp(this, 6), 0);
        b.setMinHeight(UiKit.dp(this, 48));
        b.setMinimumHeight(UiKit.dp(this, 48));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout afRow(Button a, Button b) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = UiKit.dp(this, 5);
        r.setLayoutParams(rlp);
        a.setLayoutParams(new LinearLayout.LayoutParams(0, UiKit.dp(this, 48), 1f));
        r.addView(a);
        if (b != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 48), 1f);
            lp.leftMargin = UiKit.dp(this, 6);
            b.setLayoutParams(lp);
            r.addView(b);
        }
        return r;
    }

    private void styleAfToggle(Button b, String text, boolean on) {
        b.setText(text);
        b.setBackground(UiKit.roundedBg(this, on ? UiKit.GREEN : UiKit.PANEL, on ? UiKit.GREEN : UiKit.BORDER, 8));
        b.setTextColor(on ? UiKit.BG : UiKit.TEXT);
    }

    private void refreshAntiFeedbackUi() {
        for (LinearLayout seg : afShiftSegs) UiKit.updateSegmented(this, seg, afShiftHzSel);
        boolean shiftOn = afShiftHzSel > 0;
        for (Button b : afSplitBtns) {
            styleAfToggle(b, afSplit ? "Shift band: Split (>1.1kHz)" : "Shift band: Full", shiftOn);
            b.setEnabled(shiftOn);
            b.setAlpha(shiftOn ? 1f : 0.55f);
        }
        for (Button b : afsBtns) styleAfToggle(b, "Auto-Notch AFS: " + (afsEnabled ? "ON" : "OFF"), afsEnabled);
        for (Button b : lpfBtns) styleAfToggle(b, "Cabin LPF 7kHz: " + (cabinLpfOn ? "ON" : "OFF"), cabinLpfOn);
        for (Button b : polBtns) styleAfToggle(b, "Phase Flip: " + (polarityInvert ? "ON" : "OFF"), polarityInvert);
        if (simpleAfSummaryTv != null) {
            String shiftTxt = afShiftHzSel > 0 ? ("+" + afShiftHzSel + "Hz") : "Shift OFF";
            simpleAfSummaryTv.setText("ANTI-FEEDBACK · " + shiftTxt
                + (afsEnabled ? " · AFS" : "")
                + (cabinLpfOn ? " · LPF" : "")
                + (polarityInvert ? " · Flip" : ""));
        }
    }

    private void onAntiFeedbackChanged() {
        pushAntiFeedbackParams();
        saveAntiFeedbackPrefs();
        refreshAntiFeedbackUi();
        pollAfsStatus(true);
    }

    /** Pushes the anti-feedback A/B state to the native engine (safe before/after any engine is open). */
    private void pushAntiFeedbackParams() {
        int mode = afShiftHzSel <= 0 ? 0 : (afSplit ? 2 : 1);
        float hz = afShiftHzSel <= 0 ? 4f : (float) afShiftHzSel;
        NativeAudioEngine.nativeSetAntiFeedbackParams(mode, hz, afsEnabled, cabinLpfOn, CABIN_LPF_HZ, polarityInvert);
    }

    /** Reads nativeGetAfsStatus() (throttled to 2x/s unless forced) into every AFS status label. */
    private void pollAfsStatus(boolean force) {
        long now = System.nanoTime();
        if (!force && now - lastAfsPollNs < 500_000_000L) return;
        lastAfsPollNs = now;
        String st;
        try {
            st = NativeAudioEngine.nativeGetAfsStatus();
        } catch (Throwable t) {
            st = null;
        }
        if (st == null || st.isEmpty()) st = afsEnabled ? "0 notches" : "0 notches [AFS off]";
        lastAfsStatus = st;
        boolean active = afsEnabled && !st.startsWith("0 ");
        for (TextView tv : afsStatusTvs) {
            tv.setText("AFS: " + st);
            tv.setTextColor(active ? UiKit.AMBER : UiKit.SUBTEXT);
        }
        if (simpleAfsTv != null) {
            simpleAfsTv.setText("AFS: " + st);
            simpleAfsTv.setTextColor(active ? UiKit.AMBER : UiKit.SUBTEXT);
        }
    }

    // ---------- Effects presets (Simple view) ----------

    /** 0 = Dry (0% echo, default), 1 = Light Room (~8% reverb), 2 = Hall (~24% reverb + subtle slapback). */
    private void applyEffectPreset(int fx, boolean showToast) {
        if (fx == 0) {
            reverbWet = 0f; reverbRoom = 0.25f; slapbackWet = 0f;
        } else if (fx == 1) {
            reverbWet = 0.08f; reverbRoom = 0.35f; slapbackWet = 0f;
        } else {
            reverbWet = 0.24f; reverbRoom = 0.72f; slapbackWet = 0.10f; slapDelayMs = 110f; slapFeedback = 0.20f;
        }
        syncVocalSliders();
        pushVocalParams();
        saveUserMix();
        if (showToast) toast("Effects: " + (fx == 0 ? "Dry" : fx == 1 ? "Light Room" : "Hall"));
    }

    /** Which effects pill matches the current echo state (for highlighting). */
    private int currentEffectIdx() {
        if (slapbackWet > 0.01f) return 2;
        if (reverbWet <= 0.001f) return 0;
        return reverbRoom >= 0.6f ? 2 : 1;
    }

    private void refreshEffectButtons() {
        int fx = currentEffectIdx();
        for (int i = 0; i < fxBtns.length; i++) {
            if (fxBtns[i] == null) continue;
            boolean a = (i == fx);
            fxBtns[i].setBackground(UiKit.roundedBg(this, a ? UiKit.CYAN : UiKit.PANEL_ALT, a ? UiKit.CYAN : UiKit.BORDER, 10));
            fxBtns[i].setTextColor(a ? UiKit.BG : UiKit.TEXT);
        }
    }

    // ---------- Persistence (mic / music / echo / anti-feedback) ----------

    private SharedPreferences uiPrefs() {
        return getSharedPreferences(UI_PREFS, MODE_PRIVATE);
    }

    private void loadUserPrefs() {
        SharedPreferences sp = uiPrefs();
        micGainDb = sp.getFloat("mic_gain_db", micGainDb);
        mic2GainDb = sp.getFloat("mic2_gain_db", mic2GainDb);
        outputPanLr = sp.getFloat("output_pan_lr", outputPanLr);
        afShiftHzSel = sp.getInt("af_shift_hz", 4);
        if (afShiftHzSel != 0 && afShiftHzSel != 2 && afShiftHzSel != 4 && afShiftHzSel != 6) afShiftHzSel = 4;
        afSplit = sp.getBoolean("af_split", true);
        afsEnabled = sp.getBoolean("af_afs", true);
        cabinLpfOn = sp.getBoolean("af_cabin_lpf", true);
        polarityInvert = sp.getBoolean("af_polarity", false);
        spotifyLevelPct = getSharedPreferences(LowLatencyHalEnabler.PREFS, MODE_PRIVATE)
            .getFloat("spotify_level_pct", 55f);
    }

    /** Re-applies the saved echo/effects after the base vocal preset (which resets reverb) on startup. */
    private void applySavedUserMix() {
        SharedPreferences sp = uiPrefs();
        if (sp.contains("fx_reverb_wet")) {
            reverbWet = Math.max(0f, Math.min(0.6f, sp.getFloat("fx_reverb_wet", 0f)));
            reverbRoom = sp.getFloat("fx_reverb_room", reverbRoom);
            slapbackWet = Math.max(0f, Math.min(0.6f, sp.getFloat("fx_slap_wet", 0f)));
            slapDelayMs = sp.getFloat("fx_slap_delay_ms", slapDelayMs);
            slapFeedback = sp.getFloat("fx_slap_fb", slapFeedback);
        }
        syncVocalSliders();
        pushVocalParams();
    }

    private void saveUserMix() {
        uiPrefs().edit()
            .putFloat("mic_gain_db", micGainDb)
            .putFloat("mic2_gain_db", mic2GainDb)
            .putFloat("output_pan_lr", outputPanLr)
            .putFloat("fx_reverb_wet", reverbWet)
            .putFloat("fx_reverb_room", reverbRoom)
            .putFloat("fx_slap_wet", slapbackWet)
            .putFloat("fx_slap_delay_ms", slapDelayMs)
            .putFloat("fx_slap_fb", slapFeedback)
            .apply();
    }

    private void onSpeakerZoneSelected(int mode) {
        if (carMode != null) carMode.setSpeakerZone(mode);
        if (simpleSpeakerZoneSeg != null) UiKit.updateSegmented(this, simpleSpeakerZoneSeg, mode);
        if (advSpeakerZoneSeg != null) UiKit.updateSegmented(this, advSpeakerZoneSeg, mode);
        if (karaokeOn && dspClient != null && dspClient.isConnected()) {
            dspClient.applySpeakerZone(mode, null);
        }
    }

    private void saveAntiFeedbackPrefs() {
        uiPrefs().edit()
            .putInt("af_shift_hz", afShiftHzSel)
            .putBoolean("af_split", afSplit)
            .putBoolean("af_afs", afsEnabled)
            .putBoolean("af_cabin_lpf", cabinLpfOn)
            .putBoolean("af_polarity", polarityInvert)
            .apply();
    }

    private float effectiveVrMusicLevelPct() {
        return karaokeOn ? spotifyLevelPct : 100f;
    }

    private void syncVocalRemoverMusicLevel() {
        if (vocalRemover != null) vocalRemover.setMusicLevelPct(effectiveVrMusicLevelPct());
    }

    private void setSpotifyLevel(float v) {
        spotifyLevelPct = v;
        getSharedPreferences(LowLatencyHalEnabler.PREFS, MODE_PRIVATE)
            .edit().putFloat("spotify_level_pct", v).apply();
        // Vocal Removal ON: apply ducking curve only while Karaoke is ON (100% / 0 dB when Karaoke is OFF).
        syncVocalRemoverMusicLevel();
        if (musicDucker != null) musicDucker.setLevelPct(v);
    }

    // ---------- Floating overlay + header status ----------

    private boolean isOverlayOn() {
        return FloatingKaraokeOverlay.isEnabled(this) && FloatingKaraokeOverlay.canDraw(this);
    }

    private void setOverlayEnabledFromUi(boolean on) {
        if (on && !FloatingKaraokeOverlay.canDraw(this)) {
            FloatingKaraokeOverlay.setEnabled(this, true); // shown automatically in onResume once granted
            FloatingKaraokeOverlay.requestPermission(this);
            refreshOverlayBtn();
            return;
        }
        KaraokeService.setOverlayEnabled(this, on);
        KaraokeService.syncKaraokeState(karaokeOn);
        refreshOverlayBtn();
        toast(on ? "Floating 🎤 toggle ON — tap it over Spotify / YouTube / Maps (drag to move, long-press to open)"
            : "Floating overlay OFF");
    }

    private void refreshOverlayBtn() {
        if (overlayBtn == null) return;
        boolean on = isOverlayOn();
        boolean compact = isCompactHeader();
        overlayBtn.setText(on ? (compact ? "FLT:ON" : "FLOAT: ON") : (compact ? "FLT" : "FLOAT"));
        overlayBtn.setBackground(UiKit.roundedBg(this, on ? UiKit.GREEN : UiKit.PANEL_ALT, on ? UiKit.GREEN : UiKit.CYAN, 10));
        overlayBtn.setTextColor(on ? UiKit.BG : UiKit.TEXT);
    }

    private void refreshSimpleUsbBanner() {
        if (simpleUsbBanner == null) return;
        if (!isUsbBackend()) {
            simpleUsbBanner.setVisibility(View.GONE);
            return;
        }
        UsbDevice d = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
        if (d == null) {
            simpleUsbBanner.setText("USB MIC UNPLUGGED — plug USB mic/adapter");
            simpleUsbBanner.setBackground(UiKit.roundedBg(this, UiKit.RED, 0, 10));
            simpleUsbBanner.setTextColor(0xFFFFFFFF);
            simpleUsbBanner.setVisibility(View.VISIBLE);
        } else if (!usbHelper.hasPermission(d)) {
            simpleUsbBanner.setText("Grant USB Perm — tap to allow USB mic");
            simpleUsbBanner.setBackground(UiKit.roundedBg(this, UiKit.AMBER, 0, 10));
            simpleUsbBanner.setTextColor(UiKit.BG);
            simpleUsbBanner.setVisibility(View.VISIBLE);
        } else {
            simpleUsbBanner.setVisibility(View.GONE);
        }
    }

    private boolean isUsbBackend() {
        return activeConfig.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO
            || activeConfig.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX;
    }

    /** Compact live status for the Simple header, e.g. "4ms HAL · F1 6ms · USB Mic · RT 38ms". */
    private void refreshStatusPill() {
        if (statusPillTv == null) return;
        lastStatusPillNs = System.nanoTime();
        LowLatencyHalEnabler.HalStatus st = LowLatencyHalEnabler.currentStatus();
        boolean halOn = st.isLowLatency();
        StringBuilder sb = new StringBuilder();
        sb.append(halOn ? String.format(Locale.US, "%.0fms HAL", st.ringMs()) : "Stock HAL");
        String mixer = "--";
        if (engineOpen) {
            try {
                String raw = (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST)
                    ? javaEngine.getTelemetryJson() : NativeAudioEngine.nativeGetTelemetryJson();
                JSONObject a = new JSONObject(raw).optJSONObject("actual");
                if (a != null) {
                    int perf = a.optInt("perf_out", 0);
                    int rate = a.optInt("rate_out", 0);
                    int buf = a.optInt("buf_out", 0);
                    String bufMs = (rate > 0 && buf > 0) ? String.format(Locale.US, " %.0fms", buf * 1000.0 / rate) : "";
                    mixer = (perf == 12 ? "F1" : (perf == 10 ? "Normal" : "Out")) + bufMs;
                }
            } catch (Exception ignored) {}
        } else {
            mixer = "idle";
        }
        sb.append(" · ").append(mixer);
        boolean usbProblem = false;
        if (isUsbBackend()) {
            UsbDevice d = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
            if (d == null) {
                sb.append(" · USB UNPLUGGED");
                usbProblem = true;
            } else if (!usbHelper.hasPermission(d)) {
                sb.append(" · USB NO PERM");
                usbProblem = true;
            } else {
                sb.append(" · USB Mic");
            }
        } else {
            sb.append(" · Built-in Mic");
        }
        if (lastMeasuredRtMs > 0) sb.append(String.format(Locale.US, " · %.0fms", lastMeasuredRtMs));
        if (carMode != null && carMode.isTaRebaseApplied()) sb.append(" · TA -").append(
            String.format(Locale.US, "%.0fms", Math.max(0f, dspClient.getLastRebaseSavedMs())));
        statusPillTv.setText(sb.toString());
        statusPillTv.setTextColor(usbProblem ? UiKit.RED : (halOn ? UiKit.GREEN : UiKit.AMBER));
    }

    private View buildNavRail() {
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setBackgroundColor(0xFF0E141C);
        rail.setPadding(UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10));
        rail.setLayoutParams(new LinearLayout.LayoutParams(UiKit.dp(this, 118), LinearLayout.LayoutParams.MATCH_PARENT));

        String[] names = { "LIVE\nKaraoke", "LAB\nAPIs", "TESTER\nSweep", "DIAG\nHW/FM" };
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
        int pad = UiKit.dp(this, 10);
        row.setPadding(pad, pad, pad, pad);

        // Col 1: Giant ON/OFF + USB Doctor + Quick Engine Switcher
        ScrollView c1sv = new ScrollView(this);
        LinearLayout.LayoutParams c1lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.95f);
        c1lp.rightMargin = UiKit.dp(this, 10);
        c1sv.setLayoutParams(c1lp);

        LinearLayout col1 = UiKit.card(this);
        col1.setGravity(Gravity.CENTER_HORIZONTAL);

        bigKaraokeBtn = new Button(this);
        bigKaraokeBtn.setText("MIC MONITOR\nOFF");
        bigKaraokeBtn.setAllCaps(false);
        bigKaraokeBtn.setTextSize(20);
        bigKaraokeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        bigKaraokeBtn.setTextColor(UiKit.TEXT);
        bigKaraokeBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.CYAN, 85));
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(UiKit.dp(this, 165), UiKit.dp(this, 165));
        btnLp.topMargin = UiKit.dp(this, 4);
        btnLp.bottomMargin = UiKit.dp(this, 10);
        bigKaraokeBtn.setLayoutParams(btnLp);
        bigKaraokeBtn.setOnClickListener(v -> toggleKaraokeMonitor());
        col1.addView(bigKaraokeBtn);

        liveLastTestTv = UiKit.mono(this, "Not tested yet — tap Re-Test", 12, UiKit.SUBTEXT);
        liveLastTestTv.setGravity(Gravity.CENTER);
        col1.addView(liveLastTestTv);

        liveDoctorTv = UiKit.mono(this, "USB Mic Doctor: scanning...", 11, UiKit.AMBER);
        liveDoctorTv.setPadding(0, UiKit.dp(this, 6), 0, UiKit.dp(this, 4));
        col1.addView(liveDoctorTv);

        // Car Karaoke Mode: reversible auto-tuner (zeroes TA, pauses visualizer/ambient hook, restores on exit!)
        LinearLayout cmRow = new LinearLayout(this);
        cmRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams cmlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cmlp.topMargin = UiKit.dp(this, 4);
        cmRow.setLayoutParams(cmlp);

        carModeToggleBtn = UiKit.pillButton(this, "Car Mode: AUTO", UiKit.GREEN, UiKit.BG);
        carModeToggleBtn.setTextSize(12);
        carModeToggleBtn.setLayoutParams(new LinearLayout.LayoutParams(0, UiKit.dp(this, 40), 1.15f));
        carModeToggleBtn.setOnClickListener(v -> {
            boolean next = !carMode.isAutoCarMode();
            carMode.setAutoCarMode(next);
            if (!next && carMode.isActive()) {
                int prev = carMode.exit(this, this::refreshCarModeUi);
                if (prev >= 0 && prev != activePresetIdx) applyVocalPreset(prev, false);
            } else if (next && karaokeOn && !carMode.isActive()) {
                boolean isUsb = (activeConfig.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO
                    || activeConfig.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
                carMode.enter(this, activePresetIdx, isUsb, this::refreshCarModeUi);
            }
            refreshCarModeUi();
            toast(next ? "Auto Car Karaoke Mode ON (restores car settings on exit)" : "Auto Car Karaoke Mode OFF");
        });

        Button cmOptBtn = UiKit.pillButton(this, "Options", UiKit.PANEL_ALT, UiKit.TEXT);
        cmOptBtn.setTextSize(12);
        LinearLayout.LayoutParams colp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 40), 0.85f);
        colp.leftMargin = UiKit.dp(this, 6);
        cmOptBtn.setLayoutParams(colp);
        cmOptBtn.setOnClickListener(v -> showCarModeOptionsDialog());
        cmRow.addView(carModeToggleBtn);
        cmRow.addView(cmOptBtn);
        col1.addView(cmRow);

        carModeStatusTv = UiKit.mono(this, "CAR MODE: STANDBY", 10, UiKit.SUBTEXT);
        carModeStatusTv.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 2));
        col1.addView(carModeStatusTv);

        fastMixerBtn = UiKit.pillButton(this, "Unlock FastMixer (~59ms)", UiKit.AMBER, UiKit.BG);
        fastMixerBtn.setTextSize(13);
        LinearLayout.LayoutParams fmlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 42));
        fmlp.topMargin = UiKit.dp(this, 4);
        fastMixerBtn.setLayoutParams(fmlp);
        fastMixerBtn.setOnClickListener(v -> onUnlockFastMixerClicked());
        col1.addView(fastMixerBtn);

        halBtn = UiKit.pillButton(this, "Enable 4ms HAL (No Laptop)", UiKit.AMBER, UiKit.BG);
        halBtn.setTextSize(13);
        LinearLayout.LayoutParams hallp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 42));
        hallp.topMargin = UiKit.dp(this, 4);
        halBtn.setLayoutParams(hallp);
        halBtn.setOnClickListener(v -> onEnableHalClicked());
        col1.addView(halBtn);

        musicCaptureBtn = UiKit.pillButton(this, "Music Capture (E3 AUX): OFF", UiKit.PANEL_ALT, UiKit.TEXT);
        musicCaptureBtn.setTextSize(13);
        LinearLayout.LayoutParams mclp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 42));
        mclp.topMargin = UiKit.dp(this, 4);
        musicCaptureBtn.setLayoutParams(mclp);
        musicCaptureBtn.setOnClickListener(v -> onMusicCaptureClicked());
        col1.addView(musicCaptureBtn);

        Button quickRetestBtn = UiKit.pillButton(this, "Quick Latency Test (2s)", UiKit.PANEL_ALT, UiKit.CYAN);
        quickRetestBtn.setTextSize(13);
        quickRetestBtn.setPadding(UiKit.dp(this, 8), 0, UiKit.dp(this, 8), 0);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 46));
        qlp.topMargin = UiKit.dp(this, 6);
        quickRetestBtn.setLayoutParams(qlp);
        quickRetestBtn.setOnClickListener(v -> { selectTab(2); runSingleTestAsync(); });
        col1.addView(quickRetestBtn);

        col1.addView(UiKit.label(this, "\nQuick Engine Switcher:", 13, UiKit.SUBTEXT, true));
        quickEngineSpinner = new Spinner(this);
        quickEngineSpinner.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
        rebuildQuickPresets();
        quickEngineSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (suppressQuickSpinner) { suppressQuickSpinner = false; return; }
                if (pos >= 0 && pos < quickConfigs.size()) {
                    copyIntoActive(quickConfigs.get(pos));
                    applyActiveEngineAsync(karaokeOn);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        col1.addView(quickEngineSpinner);
        c1sv.addView(col1);
        row.addView(c1sv);

        // Col 2: Meters, 1-Tap Vocal Presets, Safety & Hardware Mic Gains
        ScrollView c2sv = new ScrollView(this);
        LinearLayout.LayoutParams c2lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.15f);
        c2lp.rightMargin = UiKit.dp(this, 10);
        c2sv.setLayoutParams(c2lp);

        LinearLayout col2 = UiKit.card(this);
        col2.addView(UiKit.label(this, "LIVE METERS & 1-TAP PRESETS", 13, UiKit.SUBTEXT, true));
        vuMeterView = new VuMeterView(this);
        vuMeterView.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 72)));
        col2.addView(vuMeterView);

        liveGateHowlTv = UiKit.mono(this, "GATE: --  HOWL: OK  L/R: --/--  RING: --", 12, UiKit.TEXT);
        liveGateHowlTv.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 8));
        col2.addView(liveGateHowlTv);

        // 4 One-Tap Vocal Presets (Clean / Car Karaoke / Hall Echo / Echo Mask)
        LinearLayout pRow1 = new LinearLayout(this);
        pRow1.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout pRow2 = new LinearLayout(this);
        pRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams r2lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        r2lp.topMargin = UiKit.dp(this, 6);
        pRow2.setLayoutParams(r2lp);

        String[] pNames = { "Clean Vocal", "Car Karaoke", "Hall Echo", "Echo Mask (30-60ms)" };
        for (int i = 0; i < 4; i++) {
            final int pidx = i;
            Button pb = UiKit.pillButton(this, pNames[i], UiKit.PANEL_ALT, UiKit.TEXT);
            pb.setTextSize(13);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 46), 1f);
            if (i % 2 == 1) lp.leftMargin = UiKit.dp(this, 6);
            pb.setLayoutParams(lp);
            pb.setOnClickListener(v -> applyVocalPreset(pidx, true));
            presetBtns[i] = pb;
            if (i < 2) pRow1.addView(pb); else pRow2.addView(pb);
        }
        col2.addView(pRow1);
        col2.addView(pRow2);

        // Input channel selector (solves right-only mics & dual-mic wireless karaoke receivers!)
        LinearLayout chWrap = UiKit.segmentedRow(this, "MIC CHANNEL (Dual Wireless Mics = AUTO or L+R)",
            new String[] { "AUTO", "L only", "R only", "L+R Sum" },
            new int[] { EngineConfig.CH_MODE_AUTO, EngineConfig.CH_MODE_L, EngineConfig.CH_MODE_R, EngineConfig.CH_MODE_SUM },
            activeConfig.inputChannelMode, v -> {
                activeConfig.inputChannelMode = v;
                NativeAudioEngine.nativeSetInputChannelMode(v);
            });
        ((LinearLayout.LayoutParams) chWrap.getLayoutParams()).topMargin = UiKit.dp(this, 8);
        col2.addView(chWrap);

        LinearLayout togglesRow = new LinearLayout(this);
        togglesRow.setOrientation(LinearLayout.HORIZONTAL);
        musicFriendlyBtn = UiKit.pillButton(this, "Spotify Mix: ON", UiKit.GREEN, UiKit.BG);
        musicFriendlyBtn.setTextSize(13);
        musicFriendlyBtn.setLayoutParams(new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
        musicFriendlyBtn.setOnClickListener(v -> {
            musicFriendly = !musicFriendly;
            musicFriendlyBtn.setText("Spotify Mix: " + (musicFriendly ? "ON" : "OFF"));
            musicFriendlyBtn.setBackground(UiKit.roundedBg(this, musicFriendly ? UiKit.GREEN : UiKit.PANEL_ALT, 0, 10));
            musicFriendlyBtn.setTextColor(musicFriendly ? UiKit.BG : UiKit.TEXT);
            pushVocalParams();
        });

        compToggleBtn = UiKit.pillButton(this, "Comp 3:1: ON", UiKit.CYAN, UiKit.BG);
        compToggleBtn.setTextSize(13);
        LinearLayout.LayoutParams ctlp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
        ctlp.leftMargin = UiKit.dp(this, 6);
        compToggleBtn.setLayoutParams(ctlp);
        compToggleBtn.setOnClickListener(v -> {
            compEnabled = !compEnabled;
            compToggleBtn.setText("Comp 3:1: " + (compEnabled ? "ON" : "OFF"));
            compToggleBtn.setBackground(UiKit.roundedBg(this, compEnabled ? UiKit.CYAN : UiKit.PANEL_ALT, 0, 10));
            compToggleBtn.setTextColor(compEnabled ? UiKit.BG : UiKit.TEXT);
            pushVocalParams();
        });
        togglesRow.addView(musicFriendlyBtn);
        togglesRow.addView(compToggleBtn);
        col2.addView(togglesRow);

        LinearLayout togglesRow2 = new LinearLayout(this);
        togglesRow2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams t2lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        t2lp.topMargin = UiKit.dp(this, 6);
        togglesRow2.setLayoutParams(t2lp);

        bypassDspBtn = UiKit.pillButton(this, "DSP: ACTIVE", UiKit.PANEL_ALT, UiKit.CYAN);
        bypassDspBtn.setTextSize(13);
        bypassDspBtn.setLayoutParams(new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f));
        bypassDspBtn.setOnClickListener(v -> {
            bypassVocalDsp = !bypassVocalDsp;
            bypassDspBtn.setText(bypassVocalDsp ? "DSP: RAW WIRE" : "DSP: ACTIVE");
            bypassDspBtn.setBackground(UiKit.roundedBg(this, bypassVocalDsp ? UiKit.AMBER : UiKit.PANEL_ALT, 0, 10));
            bypassDspBtn.setTextColor(bypassVocalDsp ? UiKit.BG : UiKit.CYAN);
            pushVocalParams();
        });

        Button resetHowlBtn = UiKit.pillButton(this, "Reset Howl/Unmute", UiKit.PANEL_ALT, UiKit.AMBER);
        resetHowlBtn.setTextSize(13);
        LinearLayout.LayoutParams rhlp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 44), 1f);
        rhlp.leftMargin = UiKit.dp(this, 6);
        resetHowlBtn.setLayoutParams(rhlp);
        resetHowlBtn.setOnClickListener(v -> {
            NativeAudioEngine.nativeResetHowl();
            toast("Howl guard reset");
        });
        togglesRow2.addView(bypassDspBtn);
        togglesRow2.addView(resetHowlBtn);
        col2.addView(togglesRow2);

        akMicGainLabel = UiKit.label(this, "\nAK7739 HW Mic Preamp (C=93): --", 12, UiKit.SUBTEXT, true);
        col2.addView(akMicGainLabel);
        col2.addView(UiKit.sliderRow(this, "AK7739 Mic Gain", -10f, 30f, 3f, 6f, "dB", val -> {
            if (dspClient != null && dspClient.isConnected()) dspClient.setMicPreampGain(Math.round(val));
        }));

        usbHwGainLabel = UiKit.label(this, "USB HW PGA Gain: n/a", 12, UiKit.SUBTEXT, true);
        col2.addView(usbHwGainLabel);
        usbBoostBtn = UiKit.pillButton(this, "USB +20dB Mic Boost: n/a", UiKit.PANEL_ALT, UiKit.SUBTEXT);
        usbBoostBtn.setTextSize(12);
        LinearLayout.LayoutParams ublp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, UiKit.dp(this, 36));
        ublp.topMargin = UiKit.dp(this, 4);
        ublp.bottomMargin = UiKit.dp(this, 2);
        usbBoostBtn.setLayoutParams(ublp);
        usbBoostBtn.setOnClickListener(v -> {
            if (!usbHelper.isHwBoostSupported()) {
                toast("This USB mic has no hardware +20 dB boost switch");
                return;
            }
            boolean next = !usbHelper.isHwBoostEnabled();
            usbHelper.setLiveHardwareBoost(next);
            syncUsbHwGainUi();
            toast(next ? "USB Hardware +20 dB Mic Boost ON" : "USB Hardware +20 dB Mic Boost OFF");
        });
        col2.addView(usbBoostBtn);
        LinearLayout uhwRow = UiKit.sliderRow(this, "USB Mic HW Gain", -20f, 24f, 2f, 0f, "dB", val -> {
            if (!syncingSliders) {
                usbHelper.setLiveHardwareGainDb(val);
                usbHwGainLabel.setText(usbHelper.getHwGainSummary());
            }
        });
        usbHwGainSb = (SeekBar) uhwRow.getTag();
        col2.addView(uhwRow);

        c2sv.addView(col2);
        row.addView(c2sv);

        // Col 3: Scrollable Fine Vocal DSP Sliders
        ScrollView sv = new ScrollView(this);
        sv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f));
        LinearLayout col3 = UiKit.card(this);
        col3.addView(UiKit.label(this, "VOCAL MIX & EFFECTS (0-SAMPLE DRY)", 13, UiKit.SUBTEXT, true));
        if (musicDucker == null) {
            musicDucker = new MusicSessionDucker(this);
            musicDucker.register();
        }
        LinearLayout spRow = UiKit.sliderRow(this, "Spotify / Music Level", 10f, 100f, 5f, spotifyLevelPct, "%", v -> {
            if (!syncingSliders) { setSpotifyLevel(v); syncVocalSliders(); }
        });
        advSpotifySb = (SeekBar) spRow.getTag(); col3.addView(spRow);
        LinearLayout mgRow = UiKit.sliderRow(this, "Mic Digital Gain", -12f, 24f, 1f, micGainDb, "dB", v -> { if (!syncingSliders) { micGainDb = v; pushVocalParams(); saveUserMix(); syncVocalSliders(); } });
        advMicSb = (SeekBar) mgRow.getTag(); col3.addView(mgRow);
        LinearLayout mg2Row = UiKit.sliderRow(this, "Mic 2 Gain (USB #2)", -12f, 24f, 1f, mic2GainDb, "dB", v -> { if (!syncingSliders) { mic2GainDb = v; pushVocalParams(); saveUserMix(); syncVocalSliders(); } });
        advMic2Sb = (SeekBar) mg2Row.getTag(); col3.addView(mg2Row);
        col3.addView(UiKit.sliderRow(this, "Monitor Level", -30f, 12f, 1f, masterGainDb, "dB", v -> { if (!syncingSliders) { masterGainDb = v; pushVocalParams(); } }));
        LinearLayout rRow = UiKit.sliderRow(this, "Reverb Wet", 0f, 1f, 0.05f, reverbWet, "", v -> { if (!syncingSliders) { reverbWet = v; pushVocalParams(); saveUserMix(); syncVocalSliders(); } });
        revWetSb = (SeekBar) rRow.getTag(); col3.addView(rRow);
        LinearLayout swRow = UiKit.sliderRow(this, "Slapback Wet", 0f, 0.6f, 0.05f, slapbackWet, "", v -> { if (!syncingSliders) { slapbackWet = v; pushVocalParams(); saveUserMix(); syncVocalSliders(); } });
        slapWetSb = (SeekBar) swRow.getTag(); col3.addView(swRow);
        LinearLayout sdRow = UiKit.sliderRow(this, "Slapback Delay", 25f, 200f, 5f, slapDelayMs, "ms", v -> { if (!syncingSliders) { slapDelayMs = v; pushVocalParams(); saveUserMix(); } });
        slapDelaySb = (SeekBar) sdRow.getTag(); col3.addView(sdRow);
        LinearLayout hpRow = UiKit.sliderRow(this, "High-Pass Filter", 60f, 180f, 10f, hpfHz, "Hz", v -> { if (!syncingSliders) { hpfHz = v; pushVocalParams(); } });
        hpfSb = (SeekBar) hpRow.getTag(); col3.addView(hpRow);
        LinearLayout gtRow = UiKit.sliderRow(this, "Noise Gate (Music Reject)", -54f, -6f, 2f, gateThrDb, "dB", v -> { if (!syncingSliders) { setGateThreshold(v); syncVocalSliders(); } });
        gateSb = (SeekBar) gtRow.getTag(); col3.addView(gtRow);
        LinearLayout epRow = UiKit.sliderRow(this, "EQ Presence", -6f, 9f, 1f, eqPresDb, "dB", v -> { if (!syncingSliders) { eqPresDb = v; pushVocalParams(); } });
        eqPresSb = (SeekBar) epRow.getTag(); col3.addView(epRow);
        LinearLayout eaRow = UiKit.sliderRow(this, "EQ Air (10kHz)", -6f, 9f, 1f, eqAirDb, "dB", v -> { if (!syncingSliders) { eqAirDb = v; pushVocalParams(); } });
        eqAirSb = (SeekBar) eaRow.getTag(); col3.addView(eaRow);
        col3.addView(buildAntiFeedbackCard());
        sv.addView(col3);
        row.addView(sv);

        return row;
    }

    private void applyVocalPreset(int idx, boolean showToast) {
        activePresetIdx = idx;
        if (idx == 0) { // Clean Vocal (dry)
            hpfHz = 150f; eqPresDb = 1f; eqAirDb = 0f; gateThrDb = -26f;
            compThrDb = -22f; compRatio = 2.8f; compMakeupDb = 4f;
            reverbWet = 0.0f; reverbRoom = 0.25f; slapbackWet = 0f; dryGainDb = 0f;
        } else if (idx == 1) { // Car Karaoke (default: dry/zero-echo for 2 mics, feedback-safe, strong music reject)
            hpfHz = 170f; eqPresDb = 0f; eqAirDb = 0f; gateThrDb = -26f;
            compThrDb = -22f; compRatio = 3.2f; compMakeupDb = 0f;
            reverbWet = 0.0f; reverbRoom = 0.25f; slapbackWet = 0f; dryGainDb = 0f;
        } else if (idx == 2) { // Hall Echo
            hpfHz = 160f; eqPresDb = 1.5f; eqAirDb = 0f; gateThrDb = -24f;
            compThrDb = -22f; compRatio = 3.2f; compMakeupDb = 5f;
            reverbWet = 0.24f; reverbRoom = 0.72f; slapbackWet = 0.10f; slapDelayMs = 110f; slapFeedback = 0.20f; dryGainDb = 0f;
        } else { // Echo Mask (30-65 ms latency!)
            hpfHz = 160f; eqPresDb = 2f; eqAirDb = 0f; gateThrDb = -32f;
            compThrDb = -20f; compRatio = 3.0f; compMakeupDb = 3f;
            reverbWet = 0.16f; reverbRoom = 0.55f; slapbackWet = 0.30f; slapFeedback = 0.18f; dryGainDb = -6f;
            slapDelayMs = (lastMeasuredRtMs > 20.0 && lastMeasuredRtMs < 150.0)
                ? (float) Math.max(35.0, Math.min(160.0, lastMeasuredRtMs + 10.0)) : 65f;
        }
        if (showToast) saveGateThreshold();                              // tapped preset: its gate becomes the user's choice
        else gateThrDb = uiPrefs().getFloat(PREF_GATE_THR, gateThrDb);   // startup / automatic switch: keep the user's choice
        for (int i = 0; i < presetBtns.length; i++) {
            boolean a = (i == idx);
            presetBtns[i].setBackground(UiKit.roundedBg(this, a ? UiKit.CYAN : UiKit.PANEL_ALT, a ? UiKit.CYAN : UiKit.BORDER, 8));
            presetBtns[i].setTextColor(a ? UiKit.BG : UiKit.TEXT);
        }
        syncVocalSliders();
        pushVocalParams();
        if (showToast) saveUserMix(); // explicit user choice: remember its echo/effects
        if (showToast) {
            String[] names = { "Clean Vocal", "Car Karaoke", "Hall Echo", "Echo Mask (delay=" + Math.round(slapDelayMs) + "ms)" };
            toast("Preset: " + names[idx]);
        }
    }

    private void syncVocalSliders() {
        syncingSliders = true;
        try {
            setSliderVal(revWetSb, 0f, 0.05f, reverbWet);
            setSliderVal(slapWetSb, 0f, 0.05f, slapbackWet);
            setSliderVal(slapDelaySb, 25f, 5f, slapDelayMs);
            setSliderVal(hpfSb, 60f, 10f, hpfHz);
            setSliderVal(gateSb, -54f, 2f, gateThrDb);
            setSliderVal(eqPresSb, -6f, 1f, eqPresDb);
            setSliderVal(eqAirSb, -6f, 1f, eqAirDb);
            setSliderVal(advMicSb, -12f, 1f, micGainDb);
            setSliderVal(simpleMicSb, -12f, 1f, micGainDb);
            setSliderVal(advMic2Sb, -12f, 1f, mic2GainDb);
            setSliderVal(simpleMic2Sb, -12f, 1f, mic2GainDb);
            setSliderVal(advSpotifySb, 10f, 5f, spotifyLevelPct);
            setSliderVal(simpleMusicSb, 10f, 5f, spotifyLevelPct);
            setSliderVal(simpleEchoSb, 0f, 2f, reverbWet * 100f);
        } finally {
            syncingSliders = false;
        }
        if (musicRejectSeg != null) UiKit.updateSegmented(this, musicRejectSeg, musicRejectStep());
        refreshEffectButtons();
    }

    private void setGateThreshold(float db) {
        gateThrDb = db;
        pushVocalParams();
        saveGateThreshold();
    }

    private void saveGateThreshold() {
        uiPrefs().edit().putFloat(PREF_GATE_THR, gateThrDb).apply();
    }

    private void saveCalibratedConfig(EngineConfig c, String label, double rtMs) {
        if (c == null) return;
        getSharedPreferences(CAL_PREFS, MODE_PRIVATE).edit()
            .putBoolean("saved", true)
            .putInt("backend", c.backend)
            .putInt("topology", c.topology)
            .putInt("perfMode", c.perfMode)
            .putInt("sharingMode", c.sharingMode)
            .putInt("mmapPolicy", c.mmapPolicy)
            .putInt("inputPreset", c.inputPreset)
            .putInt("outputUsage", c.outputUsage)
            .putInt("sampleRate", c.sampleRate)
            .putInt("openSlStreamType", c.openSlStreamType)
            .putInt("format", c.format)
            .putInt("inChannels", c.inChannels)
            .putInt("bufferBursts", c.bufferBursts)
            .putBoolean("exactBufferBursts", c.exactBufferBursts)
            .putBoolean("usbReapInCallback", c.usbReapInCallback)
            .putBoolean("ak7739Bypass", c.ak7739Bypass)
            .putString("label", label != null ? label : c.shortSummary())
            .putFloat("rt_ms", (float) rtMs)
            .apply();
        updateCalibrateStatusUi();
    }

    private boolean loadCalibratedConfig() {
        SharedPreferences sp = getSharedPreferences(CAL_PREFS, MODE_PRIVATE);
        if (!sp.getBoolean("saved", false)) {
            updateCalibrateStatusUi();
            return false;
        }
        int savedBackend = sp.getInt("backend", activeConfig.backend);
        if ((savedBackend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO || savedBackend == EngineConfig.BACKEND_USB_UAC_DUPLEX)
                && selectedUsbDevice == null) {
            updateCalibrateStatusUi();
            return false; // USB mic not attached right now; keep safe fallback
        }
        activeConfig.backend = savedBackend;
        activeConfig.topology = sp.getInt("topology", activeConfig.topology);
        activeConfig.perfMode = sp.getInt("perfMode", activeConfig.perfMode);
        activeConfig.sharingMode = sp.getInt("sharingMode", activeConfig.sharingMode);
        activeConfig.mmapPolicy = sp.getInt("mmapPolicy", activeConfig.mmapPolicy);
        activeConfig.inputPreset = sp.getInt("inputPreset", activeConfig.inputPreset);
        activeConfig.outputUsage = sp.getInt("outputUsage", activeConfig.outputUsage);
        activeConfig.sampleRate = sp.getInt("sampleRate", activeConfig.sampleRate);
        activeConfig.openSlStreamType = sp.getInt("openSlStreamType", activeConfig.openSlStreamType);
        activeConfig.format = sp.getInt("format", activeConfig.format);
        activeConfig.inChannels = sp.getInt("inChannels", activeConfig.inChannels);
        activeConfig.bufferBursts = sp.getInt("bufferBursts", activeConfig.bufferBursts);
        activeConfig.exactBufferBursts = sp.getBoolean("exactBufferBursts", activeConfig.exactBufferBursts);
        activeConfig.usbReapInCallback = sp.getBoolean("usbReapInCallback", activeConfig.usbReapInCallback);
        activeConfig.ak7739Bypass = sp.getBoolean("ak7739Bypass", activeConfig.ak7739Bypass);
        float rt = sp.getFloat("rt_ms", -1f);
        if (rt > 0f) {
            lastMeasuredRtMs = rt;
            updateLatencyBadge(rt);
        }
        updateCalibrateStatusUi();
        updateKaraokeUi();
        return true;
    }

    private void clearCalibratedConfig() {
        getSharedPreferences(CAL_PREFS, MODE_PRIVATE).edit().clear().apply();
        EngineConfig def = new EngineConfig();
        def.nativeRate = activeConfig.nativeRate;
        def.nativeBurst = activeConfig.nativeBurst;
        if (selectedUsbDevice != null) def.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
        copyIntoActive(def);
        updateCalibrateStatusUi();
        applyActiveEngineAsync(false);
        toast("Cleared saved calibration — restored defaults");
    }

    private void updateCalibrateStatusUi() {
        if (calibrateStatusTv == null) return;
        SharedPreferences sp = getSharedPreferences(CAL_PREFS, MODE_PRIVATE);
        if (sp.getBoolean("saved", false)) {
            String lbl = sp.getString("label", activeConfig.shortSummary());
            float rt = sp.getFloat("rt_ms", -1f);
            calibrateStatusTv.setText(rt > 0f
                ? String.format(Locale.US, "Calibrated: %s (%.1f ms) · auto-loads on startup", lbl, rt)
                : ("Calibrated: " + lbl + " · auto-loads on startup"));
            calibrateStatusTv.setTextColor(UiKit.GREEN);
        } else {
            calibrateStatusTv.setText("Tests USB UAC, AAudio, OpenSL, Java, bursts & DSP — applies & saves lowest-latency stable config");
            calibrateStatusTv.setTextColor(UiKit.SUBTEXT);
        }
    }

    /** Music Reject pill nearest to the current gate threshold (the Advanced slider can sit in between). */
    private int musicRejectStep() {
        if (gateThrDb < (REJECT_LOW_DB + REJECT_MED_DB) / 2f) return REJECT_LOW_DB;
        return gateThrDb < (REJECT_MED_DB + REJECT_HIGH_DB) / 2f ? REJECT_MED_DB : REJECT_HIGH_DB;
    }

    private static void setSliderVal(SeekBar sb, float min, float step, float val) {
        if (sb == null) return;
        int p = Math.max(0, Math.min(sb.getMax(), Math.round((val - min) / step)));
        sb.setProgress(p);
    }

    // ---------- TAB 2: ENGINE LAB ----------

    private View buildTabLab() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int pad = UiKit.dp(this, 10);
        row.setPadding(pad, pad, pad, pad);

        ScrollView sv = new ScrollView(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.25f);
        slp.rightMargin = UiKit.dp(this, 10);
        sv.setLayoutParams(slp);

        LinearLayout left = UiKit.card(this);

        // One-tap Auto-Calibrate Best Latency card
        LinearLayout calBox = new LinearLayout(this);
        calBox.setOrientation(LinearLayout.VERTICAL);
        calBox.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 8), UiKit.dp(this, 10), UiKit.dp(this, 8));
        calBox.setBackground(UiKit.roundedBg(this, 0xFF142822, UiKit.GREEN, 8));
        LinearLayout.LayoutParams calLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        calLp.bottomMargin = UiKit.dp(this, 10);
        calBox.setLayoutParams(calLp);

        LinearLayout calRow = new LinearLayout(this);
        calRow.setOrientation(LinearLayout.HORIZONTAL);
        calRow.setGravity(Gravity.CENTER_VERTICAL);
        Button autoCalLabBtn = UiKit.pillButton(this, "⚡ Auto-Calibrate Best Latency", UiKit.GREEN, UiKit.BG);
        autoCalLabBtn.setOnClickListener(v -> startAutoCalibrate());
        calRow.addView(autoCalLabBtn);

        Button resetCalBtn = UiKit.pillButton(this, "Reset", UiKit.PANEL_ALT, UiKit.SUBTEXT);
        LinearLayout.LayoutParams rclp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rclp.leftMargin = UiKit.dp(this, 8);
        resetCalBtn.setLayoutParams(rclp);
        resetCalBtn.setOnClickListener(v -> clearCalibratedConfig());
        calRow.addView(resetCalBtn);
        calBox.addView(calRow);

        calibrateStatusTv = UiKit.mono(this, "", 11, UiKit.SUBTEXT);
        calibrateStatusTv.setPadding(0, UiKit.dp(this, 6), 0, 0);
        calBox.addView(calibrateStatusTv);
        left.addView(calBox);
        updateCalibrateStatusUi();

        left.addView(UiKit.segmentedRow(this, "AUDIO BACKEND (USB→AA bypasses Android USB HAL like WaveEditor!)",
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

        left.addView(UiKit.segmentedRow(this, "OUTPUT USAGE (Spotify mix & HAL route A/B)",
            new String[] { "GAME", "MEDIA", "NAV", "SONIF", "ALARM" },
            new int[] { EngineConfig.USAGE_GAME, EngineConfig.USAGE_MEDIA,
                        EngineConfig.USAGE_NAV_GUIDANCE, EngineConfig.USAGE_SONIFICATION, EngineConfig.USAGE_ALARM },
            activeConfig.outputUsage, v -> activeConfig.outputUsage = v));

        left.addView(UiKit.segmentedRow(this, "OPENSL STREAM TYPE (only when Backend=OpenSL)",
            new String[] { "MEDIA", "SYS", "ALARM", "NOTIF" },
            new int[] { EngineConfig.SL_STREAM_MEDIA, EngineConfig.SL_STREAM_SYSTEM,
                        EngineConfig.SL_STREAM_ALARM, EngineConfig.SL_STREAM_NOTIFICATION },
            activeConfig.openSlStreamType, v -> activeConfig.openSlStreamType = v));

        left.addView(UiKit.segmentedRow(this, "SAMPLE RATE & BUFFER MULTIPLIER",
            new String[] { "Native", "48 kHz", "44.1 kHz" },
            new int[] { 0, 48000, 44100 },
            activeConfig.sampleRate, v -> activeConfig.sampleRate = v));

        left.addView(UiKit.segmentedRow(this, "OUTPUT BUFFER BURSTS / MIN-FILL RING MARGIN",
            new String[] { "1×b / 0.5ms", "2×b / 1ms", "2×b / 2ms", "4×b / 4ms" },
            new int[] { 10, 21, 22, 44 },
            10, v -> {
                activeConfig.bufferBursts = v / 10;
                activeConfig.bufferFrames = 0;
                activeConfig.exactBufferBursts = false;
                activeConfig.ringMarginMs = (v % 10 == 0) ? 0.5f : (float) (v % 10);
            }));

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

        // Direct USB Device Picker (avoids grabbing DVR dashcam mic!)
        left.addView(UiKit.label(this, "DIRECT USB AUDIO DEVICE (ranked — DVR cams penalized):", 13, UiKit.CYAN, true));
        usbDeviceSpinner = new Spinner(this);
        usbDeviceSpinner.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.CYAN, 8));
        usbDeviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos >= 0 && pos < usbAudioDevices.size()) {
                    selectedUsbDevice = usbAudioDevices.get(pos);
                    usbHelper.setPreferredDevice(selectedUsbDevice);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        left.addView(usbDeviceSpinner);

        // Optional 2nd Direct USB Mic Picker
        left.addView(UiKit.label(this, "2ND USB MIC (optional dual-mic input on another port):", 13, UiKit.CYAN, true));
        usbDevice2Spinner = new Spinner(this);
        usbDevice2Spinner.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
        usbDevice2Spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (suppressUsb2Spinner) return;
                if (pos == 0) {
                    selectedUsbDevice2 = null;
                    mic2Enabled = false;
                } else if (pos - 1 < usbAudioDevices2.size()) {
                    selectedUsbDevice2 = usbAudioDevices2.get(pos - 1);
                    mic2Enabled = true;
                }
                pushVocalParams();
                updateSimpleMic2Visibility();
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        left.addView(usbDevice2Spinner);

        advSpeakerZoneSeg = UiKit.segmentedRow(this, "SPEAKER ZONE (AK7739 C=53 — affects music + mic, auto-restores)",
            new String[] { "All", "Rear Focus", "Rear Min-Front" },
            new int[] { SyuDspClient.ZONE_ALL, SyuDspClient.ZONE_REAR_FOCUS, SyuDspClient.ZONE_REAR_MIN_FRONT },
            carMode != null ? carMode.getSpeakerZone() : SyuDspClient.ZONE_ALL,
            this::onSpeakerZoneSelected);
        left.addView(advSpeakerZoneSeg);

        int panInit = outputPanLr < -0.5f ? -1 : (outputPanLr > 0.5f ? 1 : 0);
        advPanSeg = UiKit.segmentedRow(this, "MIC OUTPUT L/R PAN (0 ms stereo pan for external splitters)",
            new String[] { "Left", "Center", "Right" },
            new int[] { -1, 0, 1 },
            panInit, v -> {
                outputPanLr = (float) v;
                pushVocalParams();
                saveUserMix();
            });
        left.addView(advPanSeg);

        left.addView(UiKit.label(this, "ANDROID INPUT DEVICE (Built-in vs HAL USB Mic):", 13, UiKit.SUBTEXT, true));
        inDeviceSpinner = new Spinner(this);
        inDeviceSpinner.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
        inDeviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos >= 0 && pos < inDeviceIds.size()) activeConfig.inDeviceId = inDeviceIds.get(pos);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        left.addView(inDeviceSpinner);

        left.addView(UiKit.label(this, "ANDROID OUTPUT DEVICE (Car Speakers vs USB DAC):", 13, UiKit.SUBTEXT, true));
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
        Button applyBtn = UiKit.pillButton(this, "APPLY & START", UiKit.CYAN, UiKit.BG);
        applyBtn.setLayoutParams(new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 1.2f));
        applyBtn.setOnClickListener(v -> applyActiveEngineAsync(karaokeOn));

        Button usbPermBtn = UiKit.pillButton(this, "Grant USB Perm", UiKit.PANEL_ALT, UiKit.AMBER);
        LinearLayout.LayoutParams uplp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 0.9f);
        uplp.leftMargin = UiKit.dp(this, 8);
        usbPermBtn.setLayoutParams(uplp);
        usbPermBtn.setOnClickListener(v -> requestSelectedUsbPermission());

        Button usb2PermBtn = UiKit.pillButton(this, "Mic 2 Perm", UiKit.PANEL_ALT, UiKit.CYAN);
        LinearLayout.LayoutParams u2lp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 0.7f);
        u2lp.leftMargin = UiKit.dp(this, 8);
        usb2PermBtn.setLayoutParams(u2lp);
        usb2PermBtn.setOnClickListener(v -> {
            if (selectedUsbDevice2 == null) toast("Plug a 2nd USB mic on another port first");
            else usbHelper.requestPermission(selectedUsbDevice2);
        });

        akBypassBtn = UiKit.pillButton(this, "AK7739: Normal", UiKit.PANEL_ALT, UiKit.TEXT);
        LinearLayout.LayoutParams aklp = new LinearLayout.LayoutParams(0, UiKit.dp(this, 52), 1.0f);
        aklp.leftMargin = UiKit.dp(this, 8);
        akBypassBtn.setLayoutParams(aklp);
        akBypassBtn.setOnClickListener(v -> toggleAk7739Bypass());

        actionRow.addView(applyBtn);
        actionRow.addView(usbPermBtn);
        actionRow.addView(usb2PermBtn);
        actionRow.addView(akBypassBtn);
        left.addView(actionRow);

        sv.addView(left);
        row.addView(sv);

        ScrollView rsv = new ScrollView(this);
        rsv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.95f));
        LinearLayout right = UiKit.card(this);
        right.addView(UiKit.label(this, "REQUESTED vs ACTUAL TELEMETRY", 14, UiKit.CYAN, true));
        telemetryTableTv = UiKit.mono(this, "Tap APPLY & START to inspect granted HAL & USB parameters.", 13, UiKit.TEXT);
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

    // ---------- TAB 3: LATENCY TESTER & ADAPTIVE SWEEP ----------

    private View buildTabTester() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = UiKit.dp(this, 10);
        root.setPadding(pad, pad, pad, pad);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        Button autoCalBtn = UiKit.pillButton(this, "⚡ Auto-Calibrate Best", UiKit.GREEN, UiKit.BG);
        autoCalBtn.setOnClickListener(v -> startAutoCalibrate());

        Button singleBtn = UiKit.pillButton(this, "▶ Single Test", UiKit.CYAN, UiKit.BG);
        singleBtn.setOnClickListener(v -> runSingleTestAsync());

        Button quickBtn = UiKit.pillButton(this, "▶▶ Quick Sweep (~30s)", UiKit.PANEL_ALT, UiKit.GREEN);
        quickBtn.setOnClickListener(v -> startSweep(false, false));

        Button fullBtn = UiKit.pillButton(this, "▶▶▶ Full Sweep (~80s)", UiKit.AMBER, UiKit.BG);
        fullBtn.setOnClickListener(v -> startSweep(true, false));

        cancelSweepBtn = UiKit.pillButton(this, "Stop", UiKit.RED, 0xFFFFFFFF);
        cancelSweepBtn.setVisibility(View.GONE);
        cancelSweepBtn.setOnClickListener(v -> { sweepRunner.cancel(); toast("Cancelling sweep..."); });

        Button selfTestBtn = UiKit.pillButton(this, "Self-Test", UiKit.PANEL_ALT, UiKit.TEXT);
        selfTestBtn.setOnClickListener(v -> runSelfTestAsync());

        Button exportBtn = UiKit.pillButton(this, "Copy Summary", UiKit.PANEL_ALT, UiKit.CYAN);
        exportBtn.setOnClickListener(v -> {
            if (!lastSummaryText.isEmpty()) copyToClipboard("DUDU7 Sweep", lastSummaryText);
            else toast("Run a sweep first");
        });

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

        addWithGap(bar, autoCalBtn, 0);
        addWithGap(bar, singleBtn, 6);
        addWithGap(bar, quickBtn, 6);
        addWithGap(bar, fullBtn, 6);
        addWithGap(bar, cancelSweepBtn, 6);
        addWithGap(bar, selfTestBtn, 6);
        addWithGap(bar, exportBtn, 6);
        addWithGap(bar, dMinus, 10);
        bar.addView(distValTv);
        bar.addView(dPlus);
        root.addView(bar);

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

    // ---------- TAB 4: DIAGNOSTICS + FM-KTV (BusKtv) MODE ----------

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
        usbBtn.setOnClickListener(v -> requestSelectedUsbPermission());

        Button neutBtn = UiKit.pillButton(this, "AK7739 TA=0", UiKit.PANEL_ALT, UiKit.CYAN);
        neutBtn.setOnClickListener(v -> {
            if (dspClient.isConnected()) dspClient.applyNeutralMinLatency(() -> { toast("AK7739 TA=0 Neutral applied"); refreshDiagnostics(); });
            else toast("com.syu.ms not connected");
        });

        Button restBtn = UiKit.pillButton(this, "Repair 4 Speakers", UiKit.GREEN, UiKit.BG);
        restBtn.setOnClickListener(v -> {
            if (dspClient.isConnected()) dspClient.restoreAllSpeakersSafe(() -> { toast("All 4 speakers repaired!"); refreshDiagnostics(); });
            else toast("com.syu.ms not connected");
        });

        Button copyBtn = UiKit.pillButton(this, "Copy Report", UiKit.PANEL_ALT, UiKit.TEXT);
        copyBtn.setOnClickListener(v -> copyToClipboard("DUDU7 Diagnostics", diagBodyTv.getText().toString()));

        Button expDiagBtn = UiKit.pillButton(this, "Export JSON", UiKit.CYAN, UiKit.BG);
        expDiagBtn.setOnClickListener(v -> exportDiagnosticsJson());

        addWithGap(btns, refBtn, 0);
        addWithGap(btns, usbBtn, 6);
        addWithGap(btns, neutBtn, 6);
        addWithGap(btns, restBtn, 6);
        addWithGap(btns, copyBtn, 6);
        addWithGap(btns, expDiagBtn, 6);
        root.addView(btns);

        // Laptop-free 4 ms HAL: boot auto-enable, Wi-Fi ADB firewall, 1-tap stock rollback
        LinearLayout halRow = new LinearLayout(this);
        halRow.setOrientation(LinearLayout.HORIZONTAL);
        halRow.setGravity(Gravity.CENTER_VERTICAL);
        halRow.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.BORDER, 8));
        halRow.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
        LinearLayout.LayoutParams hrlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hrlp.topMargin = UiKit.dp(this, 6);
        halRow.setLayoutParams(hrlp);

        halDiagTv = UiKit.mono(this, "HAL: ?", 12, UiKit.SUBTEXT);
        halAutoBootBtn = UiKit.pillButton(this, "Boot 4ms HAL: ON", UiKit.GREEN, UiKit.BG);
        halAutoBootBtn.setOnClickListener(v -> {
            boolean next = !LowLatencyHalEnabler.isAutoBootEnabled(this);
            LowLatencyHalEnabler.setAutoBootEnabled(this, next);
            toast(next ? "4ms HAL will auto-enable on cold boot" : "Cold boot keeps stock 40ms HAL");
            refreshHalUi();
        });
        halFirewallBtn = UiKit.pillButton(this, "FW Wi-Fi ADB 5555: OFF", UiKit.PANEL_ALT, UiKit.TEXT);
        halFirewallBtn.setOnClickListener(v -> onHalFirewallToggled());
        Button halRestoreBtn = UiKit.pillButton(this, "Restore Stock 40ms HAL", UiKit.PANEL_ALT, UiKit.RED);
        halRestoreBtn.setOnClickListener(v -> runHalRestore());

        halRow.addView(halDiagTv);
        addWithGap(halRow, halAutoBootBtn, 10);
        addWithGap(halRow, halFirewallBtn, 6);
        addWithGap(halRow, halRestoreBtn, 6);
        root.addView(halRow);

        // Live vocal removal safety: 1-tap force-unmute of Spotify / YouTube (AppOps PLAY_AUDIO allow)
        LinearLayout vrDiagRow = new LinearLayout(this);
        vrDiagRow.setOrientation(LinearLayout.HORIZONTAL);
        vrDiagRow.setGravity(Gravity.CENTER_VERTICAL);
        vrDiagRow.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.BORDER, 8));
        vrDiagRow.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
        LinearLayout.LayoutParams vrlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vrlp.topMargin = UiKit.dp(this, 6);
        vrDiagRow.setLayoutParams(vrlp);
        vrDiagTv = UiKit.mono(this, "Vocal Removal: OFF", 12, UiKit.SUBTEXT);
        vrDiagTv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button vrRestoreBtn = UiKit.pillButton(this, "Restore Spotify Audio (AppOps)", UiKit.PANEL_ALT, UiKit.AMBER);
        vrRestoreBtn.setOnClickListener(v -> forceRestoreMusicAudio());
        vrDiagRow.addView(vrDiagTv);
        addWithGap(vrDiagRow, vrRestoreBtn, 10);
        root.addView(vrDiagRow);

        // E-2: Built-in FYT BusKtv FM-Karaoke Mode (switches AK7739 to FM IN1 + TwII2s Android mix!)
        LinearLayout fmRow = new LinearLayout(this);
        fmRow.setOrientation(LinearLayout.HORIZONTAL);
        fmRow.setGravity(Gravity.CENTER_VERTICAL);
        fmRow.setBackground(UiKit.roundedBg(this, UiKit.PANEL, UiKit.BORDER, 8));
        fmRow.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 6), UiKit.dp(this, 10), UiKit.dp(this, 6));
        LinearLayout.LayoutParams fmlp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fmlp.topMargin = UiKit.dp(this, 6);
        fmRow.setLayoutParams(fmlp);

        TextView fmLbl = UiKit.label(this, "DUDU7 FM-KTV (BusKtv / TwII2s Mix): ", 13, UiKit.AMBER, true);
        Button fmDown = UiKit.pillButton(this, "−", UiKit.PANEL_ALT, UiKit.TEXT);
        fmFreqTv = UiKit.mono(this, "88.0 MHz", 14, UiKit.TEXT);
        fmFreqTv.setPadding(UiKit.dp(this, 8), 0, UiKit.dp(this, 8), 0);
        Button fmUp = UiKit.pillButton(this, "+", UiKit.PANEL_ALT, UiKit.TEXT);
        Button fmGo = UiKit.pillButton(this, "Launch FM-KTV (ACTION_OPEN_RADIO)", UiKit.AMBER, UiKit.BG);

        fmDown.setOnClickListener(v -> {
            fmKtvFreq100 = Math.max(8750, fmKtvFreq100 - 10);
            fmFreqTv.setText(String.format(Locale.US, "%.1f MHz", fmKtvFreq100 / 100.0));
        });
        fmUp.setOnClickListener(v -> {
            fmKtvFreq100 = Math.min(10800, fmKtvFreq100 + 10);
            fmFreqTv.setText(String.format(Locale.US, "%.1f MHz", fmKtvFreq100 / 100.0));
        });
        fmGo.setOnClickListener(v -> launchBusKtvFmMode());

        fmRow.addView(fmLbl);
        fmRow.addView(fmDown);
        fmRow.addView(fmFreqTv);
        fmRow.addView(fmUp);
        addWithGap(fmRow, fmGo, 10);
        root.addView(fmRow);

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

    private void launchBusKtvFmMode() {
        new AlertDialog.Builder(this)
            .setTitle("Launch FYT FM-KTV Mode?")
            .setMessage(String.format(Locale.US,
                "This broadcasts com.action.ACTION_OPEN_RADIO (%.1f MHz) to com.syu.ms.\n\n"
                + "• AK7739 switches to FM Tuner (IN1) for ~1-5ms wireless FM mic latency\n"
                + "• Enables TwII2s (second I2S) so Android backing audio mixes over the FM mic\n"
                + "• You can also run a latency test while active to check second-I2S output latency!\n\n"
                + "Note: Switch audio source manually in DuduOS afterwards to return to normal Player mode.",
                fmKtvFreq100 / 100.0))
            .setPositiveButton("Broadcast FM-KTV", (d, w) -> {
                Intent i = new Intent("com.action.ACTION_OPEN_RADIO");
                i.putExtra("extra_radio_frequence", fmKtvFreq100);
                sendBroadcast(i);
                toast("Sent ACTION_OPEN_RADIO @ " + String.format(Locale.US, "%.1f MHz", fmKtvFreq100 / 100.0));
            })
            .setNegativeButton("Cancel", null)
            .show();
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
        if (sweepActive) { toast("Wait for latency sweep to finish"); return; }
        if (karaokeOn) { setKaraokeActive(false); return; }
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
        setKaraokeActive(on, false);
    }

    private void setKaraokeActive(boolean on, boolean keepNotificationMuted) {
        pendingAutorunKaraokeOn = false;
        karaokeOn = on;
        desiredKaraokeOn = on;
        syncVocalRemoverMusicLevel();
        if (on) {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(60 * 60 * 1000L);
            boolean autoMode = (carMode != null && carMode.isAutoCarMode());
            if (autoMode) {
                // Auto-prefer Direct USB UAC (1x burst) when a permitted USB mic is attached!
                if (carMode.isPreferUsbMicEnabled()
                    && activeConfig.backend != EngineConfig.BACKEND_USB_UAC_TO_AAUDIO
                    && activeConfig.backend != EngineConfig.BACKEND_USB_UAC_DUPLEX) {
                    UsbDevice u = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
                    if (u != null && usbHelper.hasPermission(u)) {
                        activeConfig.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
                        activeConfig.bufferBursts = 1;
                        engineOpen = false; // reopen on Direct USB UAC
                    }
                }
                boolean isUsb = (activeConfig.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO
                    || activeConfig.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
                carMode.enter(this, activePresetIdx, isUsb, this::refreshCarModeUi);
                if (carMode.isAutoEchoMaskEnabled() && lastMeasuredRtMs >= 30.0 && lastMeasuredRtMs <= 75.0 && activePresetIdx != 3) {
                    applyVocalPreset(3, false);
                }
            }
            KaraokeService.startOrUpdate(this, activeConfig.shortSummary(), true);
            applySpotifyDuck(true);
            if (!engineOpen) {
                applyActiveEngineAsync(true);
                return;
            }
            NativeAudioEngine.nativeResetHowl();
            if (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST) javaEngine.setKaraokeEnabled(true);
            else NativeAudioEngine.nativeSetKaraokeEnabled(true);
        } else {
            resumeOnUsbAttach = false;
            recoveringDisconnect = false;
            suppressRtErrUntilReopen = false;
            mainHandler.removeCallbacks(vrFastMixerCheck);
            if (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST) javaEngine.setKaraokeEnabled(false);
            else NativeAudioEngine.nativeSetKaraokeEnabled(false);
            applySpotifyDuck(false);
            exitCarModeIfActive();
            if (keepNotificationMuted) {
                KaraokeService.startOrUpdate(this, activeConfig.shortSummary(), false);
            } else {
                KaraokeService.stop(this);
            }
            releaseWakeLockIfHeld();
        }
        updateKaraokeUi();
    }

    private void exitCarModeIfActive() {
        if (carMode != null && carMode.isActive()) {
            int prevPreset = carMode.exit(this, this::refreshCarModeUi);
            if (prevPreset >= 0 && prevPreset != activePresetIdx) applyVocalPreset(prevPreset, false);
        }
    }

    private void releaseWakeLockIfHeld() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private void applySpotifyDuck(boolean active) {
        if (musicDucker != null) {
            musicDucker.setActive(active, spotifyLevelPct);
        }
    }

    private void triggerPanicMute() {
        karaokeOn = false;
        desiredKaraokeOn = false;
        resumeOnUsbAttach = false;
        pendingAutorunKaraokeOn = false;
        recoveringDisconnect = false;
        suppressRtErrUntilReopen = false;
        openGeneration.incrementAndGet();
        mainHandler.removeCallbacks(vrStopDebounce);
        mainHandler.removeCallbacks(vrProjectionGraceCheck);
        mainHandler.removeCallbacks(vrFastMixerCheck);
        NativeAudioEngine.nativePanicMute();
        if (musicBridge != null && (musicBridge.isRunning() || musicCaptureStarting)) {
            musicBridge.stop("panic mute");
        }
        setVocalRemovalSliderSilently(0f);
        vrProjectionPending = false;
        vrPendingProjectionOnResume = false;
        vrProjectionResultReceived = false;
        vrRootForeground = false;
        vrWasLiveOrActive = false;
        if (vocalRemover != null) vocalRemover.stop("panic mute"); // also restores Spotify's own playback
        KaraokeService.stopMediaReplay(this);
        KaraokeService.stopProjection(this);
        javaEngine.setKaraokeEnabled(false);
        applySpotifyDuck(false);
        syncVocalRemoverMusicLevel();
        exitCarModeIfActive();
        KaraokeService.stop(this);
        releaseWakeLockIfHeld();
        updateKaraokeUi();
        updateVocalRemovalUi();
        toast("PANIC MUTE ENGAGED — Car settings restored");
    }

    private void showCarModeOptionsDialog() {
        if (carMode == null) return;
        final String[] items = new String[] {
            "Rebase TA -4ms (Exact Restore) — C=32 only, stereo imaging kept",
            "Pause Hey Google Hotword on built-in mic (~15 ms, " + (carMode.hasWriteSecureSettings() ? "READY" : "needs ADB pm grant") + ")",
            "Pause DuduOS Dock Visualizer / Ambient Rhythm (auto-restored hook)",
            "Sustained Performance CPU mode (prevents thermal jitter)",
            "Auto-switch to Echo Mask at 30-75 ms latency (default OFF; adds echo)",
            "Auto-prefer Direct USB UAC mic when attached & permitted",
            "Auto-restore AK7739 HW Mic Preamp (C=93) on exit"
        };
        final boolean[] checked = new boolean[] {
            carMode.isZeroTaEnabled(),
            carMode.isPauseHotwordEnabled(),
            carMode.isPauseVisualizerEnabled(),
            carMode.isSustainedPerfEnabled(),
            carMode.isAutoEchoMaskEnabled(),
            carMode.isPreferUsbMicEnabled(),
            carMode.isRestoreMicGainEnabled()
        };
        new AlertDialog.Builder(this)
            .setTitle("Car Karaoke Mode (Auto-Restores on Exit)")
            .setMultiChoiceItems(items, checked, (dialog, which, isChecked) -> {
                switch (which) {
                    case 0: carMode.setZeroTaEnabled(isChecked); break;
                    case 1: carMode.setPauseHotwordEnabled(isChecked); break;
                    case 2: carMode.setPauseVisualizerEnabled(isChecked); break;
                    case 3: carMode.setSustainedPerfEnabled(isChecked); break;
                    case 4: carMode.setAutoEchoMaskEnabled(isChecked); break;
                    case 5: carMode.setPreferUsbMicEnabled(isChecked); break;
                    case 6: carMode.setRestoreMicGainEnabled(isChecked); break;
                }
                refreshCarModeUi();
            })
            .setNeutralButton("Voice / Assistant Settings", (d, w) -> {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS));
                } catch (Throwable t) {
                    toast("Open Android Settings -> Google -> Voice Match to toggle Hey Google");
                }
            })
            .setPositiveButton("Done", null)
            .show();
    }

    private void refreshCarModeUi() {
        if (carMode == null) return;
        if (carModeToggleBtn != null) {
            boolean auto = carMode.isAutoCarMode();
            boolean act = carMode.isActive();
            carModeToggleBtn.setText(act ? "Car Mode: ACTIVE" : (auto ? "Car Mode: AUTO" : "Car Mode: OFF"));
            int bg = act ? UiKit.AMBER : (auto ? UiKit.GREEN : UiKit.PANEL_ALT);
            int fg = (act || auto) ? UiKit.BG : UiKit.TEXT;
            carModeToggleBtn.setBackground(UiKit.roundedBg(this, bg, 0, 10));
            carModeToggleBtn.setTextColor(fg);
        }
        if (carModeStatusTv != null) {
            boolean isUsb = (activeConfig.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO
                || activeConfig.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
            String rawTel = (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST)
                ? javaEngine.getTelemetryJson() : NativeAudioEngine.nativeGetTelemetryJson();
            carModeStatusTv.setText(carMode.buildStatusSummary(isUsb, engineOpen, rawTel));
            carModeStatusTv.setTextColor(carMode.isActive() ? UiKit.AMBER : UiKit.SUBTEXT);
        }
        if (akBypassBtn != null && dspClient != null) {
            boolean n = dspClient.isNeutralActive();
            akBypassBtn.setText(n ? "AK7739: TA override" : "AK7739: Normal");
            akBypassBtn.setBackground(UiKit.roundedBg(this, n ? UiKit.AMBER : UiKit.PANEL_ALT, 0, 10));
            akBypassBtn.setTextColor(n ? UiKit.BG : UiKit.TEXT);
        }
        if (fastMixerBtn != null) {
            String rawTel = (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST)
                ? javaEngine.getTelemetryJson() : NativeAudioEngine.nativeGetTelemetryJson();
            Boolean fast = CarKaraokeModeManager.isFastMixerGranted(rawTel);
            if (Boolean.TRUE.equals(fast)) {
                fastMixerBtn.setText("FastMixer: LOCKED ON (~59ms)");
                fastMixerBtn.setBackground(UiKit.roundedBg(this, UiKit.GREEN, 0, 10));
                fastMixerBtn.setTextColor(UiKit.BG);
            } else if (fastMixerWatcherActive) {
                fastMixerBtn.setText("Watching for FastMixer...");
                fastMixerBtn.setBackground(UiKit.roundedBg(this, UiKit.CYAN, 0, 10));
                fastMixerBtn.setTextColor(UiKit.BG);
            } else {
                fastMixerBtn.setText("Unlock FastMixer (~59ms)");
                fastMixerBtn.setBackground(UiKit.roundedBg(this, UiKit.AMBER, 0, 10));
                fastMixerBtn.setTextColor(UiKit.BG);
            }
        }
    }

    private void onUnlockFastMixerClicked() {
        if (sweepActive) { toast("Wait for sweep to finish"); return; }
        String rawTel = (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST)
            ? javaEngine.getTelemetryJson() : NativeAudioEngine.nativeGetTelemetryJson();
        if (engineOpen && Boolean.TRUE.equals(CarKaraokeModeManager.isFastMixerGranted(rawTel))) {
            toast("FastMixer (F1) is already locked ON (~59 ms)!");
            refreshCarModeUi();
            return;
        }
        // Prefer Direct USB UAC if a permitted USB mic is attached so the caught FastMixer stream is immediately ready!
        UsbDevice u = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
        if (u != null && usbHelper.hasPermission(u)) {
            activeConfig.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
            activeConfig.bufferBursts = 1; // auto-clamps to 2x (10ms, 0 xruns) on 5ms FastMixer
        }

        new AlertDialog.Builder(this)
            .setTitle("Unlock FastMixer (~107 ms → ~59 ms)")
            .setMessage("DuduOS Launcher's Session-0 Visualizer blocks FastMixer when a stream first opens.\n\n"
                + "1. Tap 'Open DuduOS App Info' below\n"
                + "2. Tap 'Force stop' → OK\n"
                + "3. Karaoke Lab will automatically catch FastMixer (F1) within 0.3s before DuduOS restarts, "
                + "and keep it locked ON while DuduOS & ambient lights continue working!\n\n"
                + "(Also broadcasts com.dudu.karaokelab.ACTION_UNLOCK_FASTMIXER for MacroDroid.)")
            .setPositiveButton("Open DuduOS App Info", (d, w) -> {
                startFastMixerCatchWatcher();
                try {
                    sendBroadcast(new Intent("com.dudu.karaokelab.ACTION_UNLOCK_FASTMIXER"));
                } catch (Throwable ignored) {}
                try {
                    Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(android.net.Uri.parse("package:com.dudu.autoui"));
                    startActivity(i);
                } catch (Throwable t) {
                    toast("Could not open App Info — force stop DuduOS Launcher manually");
                }
            })
            .setNeutralButton("Retry Now", (d, w) -> applyActiveEngineAsync(karaokeOn))
            .setNegativeButton("Cancel", null)
            .show();
    }

    // ==================== LAPTOP-FREE 4 MS HAL (audio_pcm.xml bind mount) ====================

    private void refreshHalUi() {
        LowLatencyHalEnabler.HalStatus st = LowLatencyHalEnabler.currentStatus();
        int target = LowLatencyHalEnabler.getTargetPeriod(this);
        boolean active = st.isLowLatency();
        if (halBtn != null) {
            String txt;
            int bg;
            if (halBusy) {
                txt = "4ms HAL: switching...";
                bg = UiKit.CYAN;
            } else if (active) {
                txt = String.format(Locale.US, "%.0fms HAL: ACTIVE (%dx%d)", st.ringMs(), st.periodSize, st.periodCount);
                bg = UiKit.GREEN;
            } else {
                txt = String.format(Locale.US, "Enable %.0fms HAL (No Laptop)", target * 2 * 1000.0 / LowLatencyHalEnabler.HAL_RATE);
                bg = UiKit.AMBER;
            }
            halBtn.setText(txt);
            halBtn.setBackground(UiKit.roundedBg(this, bg, 0, 10));
            halBtn.setTextColor(UiKit.BG);
            halBtn.setEnabled(!halBusy);
        }
        if (headerHalBtn != null) {
            // Simple view only: compact 1-tap enable, hidden once the low-latency HAL is active.
            headerHalBtn.setVisibility((!advancedMode && !active) ? View.VISIBLE : View.GONE);
            headerHalBtn.setText(halBusy ? "HAL…" : String.format(Locale.US, "%.0fms HAL",
                target * 2 * 1000.0 / LowLatencyHalEnabler.HAL_RATE));
            headerHalBtn.setEnabled(!halBusy);
        }
        refreshStatusPill();
        if (halDiagTv != null) {
            halDiagTv.setText("HAL: " + st.summary());
            halDiagTv.setTextColor(active ? UiKit.GREEN : UiKit.SUBTEXT);
        }
        if (halAutoBootBtn != null) {
            boolean on = LowLatencyHalEnabler.isAutoBootEnabled(this);
            halAutoBootBtn.setText(on ? "Boot 4ms HAL: ON" : "Boot 4ms HAL: OFF");
            halAutoBootBtn.setBackground(UiKit.roundedBg(this, on ? UiKit.GREEN : UiKit.PANEL_ALT, 0, 10));
            halAutoBootBtn.setTextColor(on ? UiKit.BG : UiKit.TEXT);
        }
        if (halFirewallBtn != null) {
            boolean on = LowLatencyHalEnabler.isFirewallEnabled(this);
            halFirewallBtn.setText(on ? "FW Wi-Fi ADB 5555: ON" : "FW Wi-Fi ADB 5555: OFF");
            halFirewallBtn.setBackground(UiKit.roundedBg(this, on ? UiKit.AMBER : UiKit.PANEL_ALT, 0, 10));
            halFirewallBtn.setTextColor(on ? UiKit.BG : UiKit.TEXT);
            halFirewallBtn.setEnabled(!halBusy);
        }
    }

    private void onEnableHalClicked() {
        if (halBusy) return;
        if (sweepActive) { toast("Wait for sweep to finish"); return; }
        runHalEnable(LowLatencyHalEnabler.getTargetPeriod(this), LowLatencyHalEnabler.isFirewallEnabled(this));
    }

    /** Applies the low-latency HAL off the UI thread, then reopens any running engine on the new 1 ms HAL burst. */
    private void runHalEnable(int period, boolean firewall) {
        if (halBusy) { toast("4ms HAL switch already in progress"); return; }
        halBusy = true;
        final boolean reopen = engineOpen && !sweepActive;
        final boolean karaokeWasOn = karaokeOn;
        refreshHalUi();
        new Thread(() -> {
            LowLatencyHalEnabler.Result r = LowLatencyHalEnabler.enable(getApplicationContext(), period, firewall);
            Log.i("DUDU_HAL", "UI enable(" + period + "): " + r);
            mainHandler.post(() -> {
                if (r.halRestarted && reopen && !isFinishing()) {
                    // Suppress updateLiveMeters() rtErr < -800 until our scheduled reopen finishes (prevents double-reopen race).
                    suppressRtErrUntilReopen = true;
                    recoveringDisconnect = true;
                    halBusy = false;
                    refreshHalUi();
                    refreshDiagnostics();
                    toast((r.ok ? "4ms HAL: " : "4ms HAL failed: ") + r.message);
                    Log.i("DUDU_HAL", "Restarting engine " + activeConfig.shortSummary() + " on new HAL");
                    applyActiveEngineAsync(karaokeWasOn && desiredKaraokeOn);
                } else {
                    halBusy = false;
                    refreshHalUi();
                    refreshDiagnostics();
                    toast((r.ok ? "4ms HAL: " : "4ms HAL failed: ") + r.message);
                }
            });
        }, "DuduHalEnable").start();
    }

    private void runHalRestore() {
        if (halBusy) { toast("HAL switch already in progress"); return; }
        halBusy = true;
        final boolean reopen = engineOpen && !sweepActive;
        final boolean karaokeWasOn = karaokeOn;
        refreshHalUi();
        new Thread(() -> {
            LowLatencyHalEnabler.Result r = LowLatencyHalEnabler.restoreStock(getApplicationContext());
            Log.i("DUDU_HAL", "UI restoreStock: " + r);
            mainHandler.post(() -> {
                if (r.halRestarted && reopen && !isFinishing()) {
                    suppressRtErrUntilReopen = true;
                    recoveringDisconnect = true;
                    halBusy = false;
                    refreshHalUi();
                    refreshDiagnostics();
                    toast(r.ok ? r.message : "Restore failed: " + r.message);
                    applyActiveEngineAsync(karaokeWasOn && desiredKaraokeOn);
                } else {
                    halBusy = false;
                    refreshHalUi();
                    refreshDiagnostics();
                    toast(r.ok ? r.message : "Restore failed: " + r.message);
                }
            });
        }, "DuduHalRestore").start();
    }

    private void onHalFirewallToggled() {
        if (halBusy) return;
        final boolean next = !LowLatencyHalEnabler.isFirewallEnabled(this);
        halBusy = true;
        refreshHalUi();
        new Thread(() -> {
            LowLatencyHalEnabler.Result r = LowLatencyHalEnabler.setWifiAdbFirewall(next);
            Log.i("DUDU_HAL", "UI firewall(" + next + "): " + r);
            mainHandler.post(() -> {
                halBusy = false;
                if (r.ok) LowLatencyHalEnabler.setFirewallEnabled(this, next);
                refreshHalUi();
                toast(r.ok ? r.message : "Firewall change failed: " + r.message);
            });
        }, "DuduHalFirewall").start();
    }

    /**
     * Polls every 250 ms for up to 25 seconds after user opens DuduOS App Info.
     * The instant com.dudu.autoui stops (Session-0 Visualizer clears), grabs FastTrack F1
     * BEFORE DuduOS auto-restarts (~1.5s later), locks it ON, and returns to Karaoke Lab!
     */
    private void startFastMixerCatchWatcher() {
        fastMixerWatcherActive = true;
        final int gen = openGeneration.incrementAndGet();
        final EngineConfig cfgCopy = activeConfig.copy();
        refreshCarModeUi();
        try {
            engineExec.execute(() -> {
                if (gen != openGeneration.get() || !fastMixerWatcherActive || isFinishing()) {
                    fastMixerWatcherActive = false;
                    mainHandler.post(this::refreshCarModeUi);
                    return;
                }
                long deadline = System.currentTimeMillis() + 25_000L;
                boolean locked = false;
                try {
                    // Close any slow NormalMixer stream first, then claim USB ONCE outside the poll loop
                    // so each FastMixer probe takes only ~15 ms (catches the ~1.5s DuduOS restart window reliably!).
                    closeAllEnginesOnExec();
                    EngineConfig c = cfgCopy.copy();
                    boolean isUsb = (c.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO || c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
                    boolean usbClaimed = false;
                    if (isUsb) {
                        UsbDevice dev = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
                        if (dev != null && usbHelper.hasPermission(dev)) {
                            usbClaimed = (usbHelper.claimAndConfigure(dev, c, c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX) == null);
                        }
                    }
                    while (fastMixerWatcherActive && gen == openGeneration.get()
                            && System.currentTimeMillis() < deadline && !isFinishing()) {
                        boolean opened = false;
                        if (isUsb) {
                            if (usbClaimed) opened = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                        } else if (c.backend != EngineConfig.BACKEND_JAVA_FAST) {
                            opened = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                        }

                        if (opened) {
                            String tel = NativeAudioEngine.nativeGetTelemetryJson();
                            if (Boolean.TRUE.equals(CarKaraokeModeManager.isFastMixerGranted(tel))) {
                                if (gen != openGeneration.get() || isFinishing()) {
                                    closeAllEnginesOnExec();
                                } else {
                                    locked = true;
                                    engineOpen = true;
                                }
                                break;
                            }
                            // Still blocked by Session-0 Visualizer -> close AAudio stream only (keep USB claimed) and retry!
                            NativeAudioEngine.nativeClose();
                        }
                        try { Thread.sleep(200); } catch (InterruptedException ignored) { break; }
                    }
                    if (!locked && usbClaimed) {
                        usbHelper.releaseClaimed(true);
                    }
                } finally {
                    fastMixerWatcherActive = false;
                }
                final boolean ok = locked;
                mainHandler.post(() -> {
                    if (gen != openGeneration.get() || isFinishing()) {
                        refreshCarModeUi();
                        return;
                    }
                    if (ok) {
                        pushVocalParams();
                        pushAntiFeedbackParams();
                        updateKaraokeUi();
                        refreshTelemetryUi();
                        toast("FastMixer LOCKED ON (~59 ms)! Ready to sing!");
                        try {
                            Intent back = new Intent(MainActivity.this, MainActivity.class);
                            back.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                            startActivity(back);
                        } catch (Throwable ignored) {}
                    } else {
                        refreshCarModeUi();
                    }
                });
            });
        } catch (Throwable rejected) {
            fastMixerWatcherActive = false;
            Log.w(TAG, "engineExec rejected FastMixerCatcher: " + rejected.getMessage());
            refreshCarModeUi();
        }
    }

    private void updateKaraokeUi() {
        // Keep the floating overlay pill in sync with every karaokeOn change (app, notification, overlay, panic...)
        if (!pendingAutorunKaraokeOn || karaokeOn) {
            KaraokeService.syncKaraokeState(karaokeOn);
        }
        if (simpleKaraokeBtn != null) {
            simpleKaraokeBtn.setText(karaokeOn ? "KARAOKE  ● ON" : "KARAOKE  OFF");
            simpleKaraokeBtn.setBackground(UiKit.roundedBg(this, karaokeOn ? UiKit.GREEN : UiKit.PANEL_ALT,
                karaokeOn ? UiKit.GREEN : UiKit.CYAN, 24));
            simpleKaraokeBtn.setTextColor(karaokeOn ? UiKit.BG : UiKit.TEXT);
        }
        if (bigKaraokeBtn == null || headerStatusTv == null) return;
        bigKaraokeBtn.setText(karaokeOn ? "MIC MONITOR\n● ON" : "MIC MONITOR\nOFF");
        bigKaraokeBtn.setBackground(UiKit.roundedBg(this, karaokeOn ? UiKit.GREEN : UiKit.PANEL_ALT,
            karaokeOn ? UiKit.GREEN : UiKit.CYAN, 85));
        bigKaraokeBtn.setTextColor(karaokeOn ? UiKit.BG : UiKit.TEXT);
        updateHeaderTitle();
        headerEngineTv.setText(activeConfig.shortSummary());
        syncUsbHwGainUi();
        refreshCarModeUi();
        refreshSimpleUsbBanner();
        refreshStatusPill();
    }

    private void syncUsbHwGainUi() {
        if (usbHwGainLabel != null) usbHwGainLabel.setText(usbHelper.getHwGainSummary());
        if (usbHwGainSb != null && usbHelper.isHwGainSupported()) {
            syncingSliders = true;
            try {
                setSliderVal(usbHwGainSb, -20f, 2f, usbHelper.getHwGainCurDb());
            } finally {
                syncingSliders = false;
            }
        }
        if (usbBoostBtn != null) {
            if (!usbHelper.isHwBoostSupported()) {
                usbBoostBtn.setText("USB +20dB Mic Boost: n/a");
                usbBoostBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
                usbBoostBtn.setTextColor(UiKit.SUBTEXT);
            } else if (usbHelper.isHwBoostEnabled()) {
                usbBoostBtn.setText("USB +20dB Mic Boost: ON");
                usbBoostBtn.setBackground(UiKit.roundedBg(this, UiKit.GREEN, UiKit.GREEN, 8));
                usbBoostBtn.setTextColor(UiKit.BG);
            } else {
                usbBoostBtn.setText("USB +20dB Mic Boost: OFF");
                usbBoostBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.AMBER, 8));
                usbBoostBtn.setTextColor(UiKit.TEXT);
            }
        }
    }

    private void pushVocalParams() {
        NativeAudioEngine.nativeSetVocalParams(
            bypassVocalDsp, micGainDb, masterGainDb, dryGainDb,
            reverbWet, reverbRoom,
            slapbackWet, slapDelayMs, slapFeedback,
            hpfHz, gateThrDb, gateEnabled,
            eqPresDb, eqAirDb,
            compEnabled, compThrDb, compRatio, compMakeupDb,
            musicFriendly, howlGuardOn
        );
        NativeAudioEngine.nativeSetMic2AndPan(mic2Enabled && selectedUsbDevice2 != null, mic2GainDb, outputPanLr);
    }

    private void updateSimpleMic2Visibility() {
        if (simpleMic2Row != null) {
            boolean show = mic2Enabled && selectedUsbDevice2 != null && isUsbBackend();
            simpleMic2Row.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    private void applyActiveEngineAsync(boolean enableKaraokeAfter) {
        applyActiveEngineAsync(enableKaraokeAfter, null);
    }

    private void applyActiveEngineAsync(boolean enableKaraokeAfter, Runnable after) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recoveringDisconnect = false;
            suppressRtErrUntilReopen = false;
            ensurePermissions();
            return;
        }
        fastMixerWatcherActive = false;
        final int gen = openGeneration.incrementAndGet();
        final EngineConfig cfgCopy = activeConfig.copy();
        headerStatusTv.setText(advancedMode ? "KARAOKE LAB  ●  OPENING ENGINE..." : "KARAOKE  ●  OPENING...");
        try {
            engineExec.execute(() -> {
                if (gen != openGeneration.get()) return;
                closeAllEnginesOnExec();
                if (gen != openGeneration.get()) return;
                EngineConfig c = cfgCopy.copy();
                boolean ok = false;
                String err = "";

                if (c.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO || c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX) {
                    UsbDevice dev = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
                    if (dev == null) {
                        err = "No USB Audio device attached";
                    } else if (!usbHelper.hasPermission(dev)) {
                        mainHandler.post(() -> usbHelper.requestPermission(dev));
                        err = "Requesting USB permission — tap again after approving";
                    } else {
                        String claimErr = usbHelper.claimAndConfigure(dev, c, c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
                        if (claimErr != null) {
                            err = claimErr;
                        } else {
                            // Optional 2nd USB Mic on another port (never blocks or fails Mic 1!)
                            UsbDevice dev2 = selectedUsbDevice2;
                            if (mic2Enabled && dev2 != null && !dev2.getDeviceName().equals(dev.getDeviceName())) {
                                if (usbHelper.hasPermission(dev2)) {
                                    String claim2Err = usbHelper.claimAndConfigureSecondary(dev2, c);
                                    if (claim2Err != null) {
                                        Log.w("DUDU_USB", "Secondary USB Mic 2 skipped: " + claim2Err);
                                    } else {
                                        Log.i("DUDU_USB", String.format(Locale.US,
                                            "USB2 claim OK: IN ep=0x%02x maxPkt=%d ch=%d %dB rate=%d int=%d",
                                            c.usb2InEp, c.usb2InMaxPkt, c.usb2InChannels, c.usb2InSubframeBytes,
                                            c.usb2InSampleRate, c.usb2InBInterval));
                                    }
                                } else {
                                    mainHandler.post(() -> usbHelper.requestPermission(dev2));
                                }
                            }
                            Log.i("DUDU_USB", String.format(Locale.US,
                                "USB claim OK: IN ep=0x%02x maxPkt=%d ch=%d %dB rate=%d int=%d | OUT ep=0x%02x maxPkt=%d ch=%d %dB rate=%d int=%d",
                                c.usbInEp, c.usbInMaxPkt, c.usbInChannels, c.usbInSubframeBytes, c.usbInSampleRate, c.usbInBInterval,
                                c.usbOutEp, c.usbOutMaxPkt, c.usbOutChannels, c.usbOutSubframeBytes, c.usbOutSampleRate, c.usbOutBInterval));
                            ok = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                            if (!ok) {
                                Log.e("DUDU_USB", "Native USB engine failed: " + NativeAudioEngine.nativeGetTelemetryJson());
                                usbHelper.releaseClaimed(true);
                            }
                        }
                    }
                } else if (c.backend == EngineConfig.BACKEND_JAVA_FAST) {
                    ok = javaEngine.open(c) && javaEngine.start();
                } else {
                    ok = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                }

                // If superseded by a newer open or stop while opening, tear down what we just opened.
                if (gen != openGeneration.get()) {
                    if (ok) closeAllEnginesOnExec();
                    return;
                }

                final boolean finalOk = ok;
                final String finalErr = err;
                mainHandler.post(() -> {
                    if (gen != openGeneration.get() || isFinishing()) return;
                    engineOpen = finalOk;
                    recoveringDisconnect = false;
                    suppressRtErrUntilReopen = false;
                    if (finalOk) {
                        pushVocalParams();
                        pushAntiFeedbackParams();
                        // Respect current user intent: if user turned Karaoke OFF while EngineOpener ran, stay OFF!
                        boolean enableNow = enableKaraokeAfter && desiredKaraokeOn;
                        karaokeOn = enableNow;
                        if (activeConfig.backend == EngineConfig.BACKEND_JAVA_FAST) javaEngine.setKaraokeEnabled(enableNow);
                        else NativeAudioEngine.nativeSetKaraokeEnabled(enableNow);
                        syncVocalRemoverMusicLevel();
                        if (enableNow) KaraokeService.startOrUpdate(this, activeConfig.shortSummary(), true);
                        toast("Engine active: " + activeConfig.shortSummary());
                    } else {
                        karaokeOn = false;
                        desiredKaraokeOn = false;
                        syncVocalRemoverMusicLevel();
                        exitCarModeIfActive();
                        KaraokeService.stop(this);
                        releaseWakeLockIfHeld();
                        toast("Engine open failed" + (finalErr.isEmpty() ? "" : ": " + finalErr));
                    }
                    updateKaraokeUi();
                    refreshTelemetryUi();
                    if (after != null) after.run();
                });
            });
        } catch (Throwable rejected) {
            recoveringDisconnect = false;
            suppressRtErrUntilReopen = false;
            Log.w(TAG, "engineExec rejected task: " + rejected.getMessage());
        }
    }

    /** Must ONLY be called on engineExec so USB claim/open/close never race across threads. */
    private void closeAllEnginesOnExec() {
        NativeAudioEngine.nativeClose();
        javaEngine.close();
        usbHelper.releaseClaimed(true);
        engineOpen = false;
    }

    private void stopAndCloseAllEnginesAsync() {
        openGeneration.incrementAndGet();
        fastMixerWatcherActive = false;
        engineOpen = false;
        try {
            engineExec.execute(this::closeAllEnginesOnExec);
        } catch (Throwable rejected) {
            Log.w(TAG, "engineExec rejected close task: " + rejected.getMessage());
        }
    }

    // ==================== SINGLE TEST & ADAPTIVE SWEEP ====================

    private void runSingleTestAsync() {
        if (sweepActive) { toast("Sweep already running"); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ensurePermissions();
            return;
        }
        fastMixerWatcherActive = false;
        final int gen = openGeneration.get();
        final EngineConfig cfgCopy = activeConfig.copy();
        final int sigType = testSignalType;
        final double distM = speakerMicDistM;
        final double tempC = cabinTempC;
        final int chMask = testChanMask;
        final float txGain = testTxGainDb;
        testerProgressTv.setText("Running acoustic chirp test on " + cfgCopy.shortSummary() + " ...");
        try {
            engineExec.execute(() -> {
                if (gen != openGeneration.get() || sweepActive || isFinishing()) return;
                if (!engineOpen) {
                    EngineConfig c = cfgCopy.copy();
                    boolean ok = false;
                    String openErr = "";
                    if (c.backend == EngineConfig.BACKEND_USB_UAC_TO_AAUDIO || c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX) {
                        UsbDevice dev = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
                        if (dev == null) {
                            openErr = "No USB Audio device attached";
                        } else if (!usbHelper.hasPermission(dev)) {
                            mainHandler.post(() -> usbHelper.requestPermission(dev));
                            openErr = "Approve USB permission popup, then tap Single Test again";
                        } else {
                            String claimErr = usbHelper.claimAndConfigure(dev, c, c.backend == EngineConfig.BACKEND_USB_UAC_DUPLEX);
                            if (claimErr != null) {
                                openErr = claimErr;
                            } else {
                                ok = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                                if (!ok) usbHelper.releaseClaimed(true);
                            }
                        }
                    } else if (c.backend == EngineConfig.BACKEND_JAVA_FAST) {
                        ok = javaEngine.open(c) && javaEngine.start();
                    } else {
                        ok = NativeAudioEngine.open(c) && NativeAudioEngine.nativeStart();
                    }
                    if (gen != openGeneration.get() || sweepActive || isFinishing()) {
                        if (ok) closeAllEnginesOnExec();
                        return;
                    }
                    engineOpen = ok;
                    if (!ok) {
                        final String msg = openErr.isEmpty() ? "Failed to open engine for test." : openErr;
                        mainHandler.post(() -> testerProgressTv.setText(msg));
                        return;
                    }
                    mainHandler.post(() -> { pushVocalParams(); pushAntiFeedbackParams(); updateKaraokeUi(); });
                    try { Thread.sleep(250); } catch (InterruptedException ignored) { return; }
                    if (gen != openGeneration.get() || sweepActive || isFinishing()) return;
                }

                String js = (cfgCopy.backend == EngineConfig.BACKEND_JAVA_FAST)
                    ? javaEngine.runSingleLatencyTest(sigType, distM, tempC, chMask, txGain, 1000.0)
                    : NativeAudioEngine.nativeRunSingleLatencyTest(sigType, distM, tempC, chMask, txGain, 1000.0);

                mainHandler.post(() -> {
                    if (!isFinishing()) displaySingleTrialJson(js);
                });
            });
        } catch (Throwable rejected) {
            Log.w(TAG, "engineExec rejected single test: " + rejected.getMessage());
        }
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
                Log.i("DUDU_RESULT", String.format(Locale.US,
                    "SINGLE preset=%d rate=%d RT=%.1fms (FA=%.1f MAX=%.1f) conf=%.2f Lout=%.1f Lin=%.1f U=%.1f [%s]",
                    activeConfig.inputPreset, activeConfig.sampleRate, rt,
                    j.optDouble("first_arrival_ms"), j.optDouble("max_peak_ms"),
                    j.optDouble("conf"), lOut, lIn, u, verdict));
                lastMeasuredRtMs = rt;
                updateLatencyBadge(rt);
                if (activePresetIdx == 3) applyVocalPreset(3, false); // auto-update Echo Mask delay!
                liveLastTestTv.setText(String.format(Locale.US, "Last: %.1f ms (conf %.2f, U=%.1f ms)", rt, j.optDouble("conf"), u));
                testerProgressTv.setText(String.format(Locale.US,
                    "DONE: RT=%.2f ms (FA=%.2f, MAX=%.2f)  conf=%.2f  PNR=%.1f dB  U=%.1f ms  [%s]",
                    rt, j.optDouble("first_arrival_ms"), j.optDouble("max_peak_ms"),
                    j.optDouble("conf"), j.optDouble("pnr_db"), u, verdict));
            } else {
                testerProgressTv.setText("Test failed: " + reason + " — raise car speaker volume & pause music.");
            }
            refreshTelemetryUi();
        } catch (Exception e) {
            testerProgressTv.setText("Parse error: " + e.getMessage());
        }
    }

    private void startAutoCalibrate() {
        if (sweepActive) { toast("Calibration already running"); return; }
        selectTab(2);
        toastLong("Auto-Calibrating: testing all audio paths & picking lowest-latency stable config...");
        startSweep(true, true);
    }

    private void startSweep(boolean full) {
        startSweep(full, false);
    }

    private void startSweep(boolean full, boolean autoApplyBest) {
        if (sweepActive) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ensurePermissions();
            return;
        }
        sweepActive = true;
        sweepAutoApplyBest = autoApplyBest;
        karaokeOn = false;
        desiredKaraokeOn = false;
        recoveringDisconnect = false;
        suppressRtErrUntilReopen = false;
        fastMixerWatcherActive = false;
        mainHandler.removeCallbacks(vrFastMixerCheck);
        final int gen = openGeneration.incrementAndGet();
        applySpotifyDuck(false);
        syncVocalRemoverMusicLevel();
        exitCarModeIfActive();
        KaraokeService.stop(this);
        releaseWakeLockIfHeld();
        engineOpen = false;
        updateKaraokeUi();
        sweepRows.clear();
        rebuildResultsTable();
        cancelSweepBtn.setVisibility(View.VISIBLE);

        // Close any active engine on engineExec FIRST so SweepRunner never races USB/AAudio open/close.
        try {
            engineExec.execute(() -> {
                closeAllEnginesOnExec();
                mainHandler.post(() -> {
                    if (!sweepActive || gen != openGeneration.get() || isFinishing()) return;
                    launchSweepRunner(full);
                });
            });
        } catch (Throwable rejected) {
            sweepActive = false;
            cancelSweepBtn.setVisibility(View.GONE);
            Log.w(TAG, "engineExec rejected sweep pre-close: " + rejected.getMessage());
        }
    }

    private void launchSweepRunner(boolean full) {
        sweepRunner.runSweep(full, speakerMicDistM, cabinTempC, testTxGainDb, testSignalType, selectedUsbDevice, new SweepRunner.Callback() {
            @Override public void onProgress(int idx, int total, String message) {
                mainHandler.post(() -> testerProgressTv.setText(String.format(Locale.US, "[%d/%d] %s", idx, total, message)));
            }

            @Override public void onRequestUsbPermission(UsbDevice dev) {
                mainHandler.post(() -> usbHelper.requestPermission(dev));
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
                    boolean autoApply = sweepAutoApplyBest;
                    sweepAutoApplyBest = false;
                    sweepActive = false;
                    cancelSweepBtn.setVisibility(View.GONE);
                    lastSummaryText = summaryText;

                    SweepRunner.SweepRow best = SweepRunner.pickBestCalibratedConfig(rows);
                    if (best != null) {
                        lastMeasuredRtMs = best.medianRtMs;
                        updateLatencyBadge(best.medianRtMs);
                        liveLastTestTv.setText(String.format(Locale.US, "Best: %s -> %.1f ms", best.id, best.medianRtMs));
                    }
                    rebuildQuickPresets();
                    if (autoApply && best != null) {
                        copyIntoActive(best.config);
                        saveCalibratedConfig(best.config, best.id + " " + best.label, best.medianRtMs);
                        applyActiveEngineAsync(false);
                        String msg = String.format(Locale.US,
                            "CALIBRATED! Best: %s (%s) -> %.1f ms — applied & saved!",
                            best.id, best.label, best.medianRtMs);
                        testerProgressTv.setText(msg);
                        toastLong(msg);
                    } else if (autoApply) {
                        testerProgressTv.setText("CALIBRATION COMPLETE: no valid acoustic loopback detected (increase speaker volume or bring mic closer).");
                        toastLong("Calibration: no valid loopback detected — raise volume slightly and retry");
                    } else {
                        testerProgressTv.setText("SWEEP COMPLETE! Saved: " + exportPath + " (tap Use on winner!)");
                        toast("Saved results to " + exportPath);
                    }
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
                    saveCalibratedConfig(r.config, r.id + " " + r.label, r.medianRtMs);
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

    // ==================== METERS, AUTO-RECOVERY & DIAGNOSTICS ====================

    private void updateLiveMeters() {
        if (vocalRemover != null && vocalRemover.isRunning() && System.nanoTime() - lastVrUiNs > 500_000_000L) {
            lastVrUiNs = System.nanoTime();
            updateVocalRemovalUi();
        }
        if (musicBridge != null && musicBridge.isRunning() && System.nanoTime() - lastMusicUiNs > 250_000_000L) {
            lastMusicUiNs = System.nanoTime();
            updateMusicCaptureUi();
        }
        NativeAudioEngine.nativeGetMeters(meterBuf);
        // Detect AAudio ERROR_DISCONNECTED (-899) and USB soft-disconnect (-200..-1) cleanly!
        int rtErr = Math.round(meterBuf[18]);
        if (rtErr < -800 && engineOpen && !sweepActive && !recoveringDisconnect && !halBusy && !suppressRtErrUntilReopen) {
            recoveringDisconnect = true;
            toast("Audio route disconnected (code " + rtErr + ") — auto-reopening...");
            mainHandler.postDelayed(() -> {
                if (isFinishing() || sweepActive || !engineOpen) {
                    recoveringDisconnect = false;
                    suppressRtErrUntilReopen = false;
                    return;
                }
                applyActiveEngineAsync(karaokeOn && desiredKaraokeOn);
            }, 250);
        } else if (rtErr < 0 && rtErr >= -200 && engineOpen && !sweepActive && !recoveringDisconnect && !halBusy && !suppressRtErrUntilReopen) {
            recoveringDisconnect = true;
            final boolean wasKaraokeOn = karaokeOn;
            toast("USB mic error (" + rtErr + ") — checking USB link...");
            mainHandler.postDelayed(() -> {
                if (isFinishing() || sweepActive) {
                    recoveringDisconnect = false;
                    suppressRtErrUntilReopen = false;
                    return;
                }
                refreshDevicesAndUsb();
                UsbDevice d = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
                if (d != null && usbHelper.hasPermission(d)) {
                    applyActiveEngineAsync(wasKaraokeOn && desiredKaraokeOn);
                } else {
                    recoveringDisconnect = false;
                    suppressRtErrUntilReopen = false;
                    resumeOnUsbAttach = wasKaraokeOn && desiredKaraokeOn;
                    karaokeOn = false;
                    desiredKaraokeOn = false;
                    applySpotifyDuck(false);
                    syncVocalRemoverMusicLevel();
                    exitCarModeIfActive();
                    KaraokeService.stop(MainActivity.this);
                    releaseWakeLockIfHeld();
                    stopAndCloseAllEnginesAsync();
                    updateKaraokeUi();
                    toast("USB mic disconnected — replug adapter to resume");
                }
            }, 400);
        }

        if (!advancedMode) {
            if (simpleVu != null) simpleVu.setLevels(meterBuf[0], meterBuf[2]);
            boolean gOpen = meterBuf[4] > 0.5f;
            boolean howl = meterBuf[5] > 0.5f;
            boolean mute = meterBuf[6] > 0.5f;
            if (simpleHowlBanner != null) {
                int wantVis = mute ? View.VISIBLE : View.GONE;
                if (simpleHowlBanner.getVisibility() != wantVis) simpleHowlBanner.setVisibility(wantVis);
            }
            if (simpleGateTv != null) {
                simpleGateTv.setText("GATE: " + (gOpen ? "OPEN" : "shut") + "  ·  HOWL: " + (mute ? "MUTED" : (howl ? "DUCK!" : "OK")));
                simpleGateTv.setTextColor(mute ? UiKit.RED : (howl ? UiKit.AMBER : (gOpen ? UiKit.GREEN : UiKit.TEXT)));
            }
            if (System.nanoTime() - lastStatusPillNs > 1_500_000_000L) refreshStatusPill();
        }
        pollAfsStatus(false);

        if (advancedMode && currentTab == 0 && vuMeterView != null) {
            vuMeterView.setLevels(meterBuf[0], meterBuf[2]);
            boolean gateOpen = meterBuf[4] > 0.5f;
            boolean howling = meterBuf[5] > 0.5f;
            boolean muted = meterBuf[6] > 0.5f;
            String howlTxt = muted ? "MUTED" : (howling ? "DUCK!" : "OK");
            double lDb = 20.0 * Math.log10(Math.max(meterBuf[16], 1e-4f));
            double rDb = 20.0 * Math.log10(Math.max(meterBuf[17], 1e-4f));
            NativeAudioEngine.nativeGetMic2Meters(meter2Buf);
            String m2Txt = "";
            if (meter2Buf[3] > 0.5f) {
                double m2Db = 20.0 * Math.log10(Math.max(meter2Buf[1], 1e-4f));
                m2Txt = String.format(Locale.US, " | M2:%.0fdB(%s)", m2Db, meter2Buf[2] > 0.5f ? "O" : "-");
            }
            liveGateHowlTv.setText(String.format(Locale.US,
                "GATE:%s HOWL:%s | L:%.0fdB R:%.0fdB%s | RING:%.1fms (m:%.1f) XR:%.0f/%.0f",
                gateOpen ? "OPEN" : "shut", howlTxt, lDb, rDb, m2Txt, meterBuf[9], meterBuf[19], meterBuf[7], meterBuf[8]));
            liveGateHowlTv.setTextColor(muted ? UiKit.RED : (howling ? UiKit.AMBER : UiKit.TEXT));
        }
    }

    // ==================== LIVE VOCAL REMOVAL (capture -> native STFT center-cut -> 48 kHz replay) ====================

    /** True while the vocal remover holds (or is about to hold) the MediaProjection foreground type. */
    private boolean isVocalRemovalProjectionBusy() {
        return vrProjectionPending || (vocalRemover != null && vocalRemover.isRunning() && !vrRootForeground);
    }

    private void setVocalRemovalSliderSilently(float pct) {
        vocalRemovalPct = pct;
        mainHandler.removeCallbacks(vrStopDebounce);
        boolean prev = syncingSliders;
        syncingSliders = true;
        try {
            setSliderVal(simpleVrSb, 0f, 5f, pct);
        } finally {
            syncingSliders = prev;
        }
        updateVocalRemovalUi();
    }

    /** Live drag handler: updates depth when already running; NEVER starts a capture mid-drag. */
    private void onVocalRemovalSliderDrag(float v) {
        vocalRemovalPct = v;
        mainHandler.removeCallbacks(vrStopDebounce);
        if (v <= 0f) {
            vrProjectionPending = false;
            vrPendingProjectionOnResume = false;
            vrProjectionResultReceived = false;
            mainHandler.removeCallbacks(vrProjectionGraceCheck);
        }
        if (vocalRemover == null) return;
        vocalRemover.setPct(v);
        if (v <= 0f && vocalRemover.isRunning()) {
            // Native output is already the exact original at 0 %; stop once the slider rests at 0.
            mainHandler.postDelayed(vrStopDebounce, 600);
        }
        updateVocalRemovalUi();
    }

    /** Finger-lift / step-button handler: starts the capture only when the user settles on > 0%. */
    private void onVocalRemovalSliderRelease(float v) {
        vocalRemovalPct = v;
        mainHandler.removeCallbacks(vrStopDebounce);
        if (vocalRemover == null) return;
        vocalRemover.setPct(v);
        if (v <= 0f) {
            vrProjectionPending = false;
            vrPendingProjectionOnResume = false;
            vrProjectionResultReceived = false;
            mainHandler.removeCallbacks(vrProjectionGraceCheck);
            if (vocalRemover.isRunning()) {
                vocalRemover.stop("slider 0%");
            } else {
                if (vrRootForeground) {
                    vrRootForeground = false;
                    KaraokeService.stopMediaReplay(this);
                }
                if (musicBridge == null || !musicBridge.isRunning()) KaraokeService.stopProjection(this);
            }
        } else if (!vocalRemover.isRunning() && !vrProjectionPending) {
            vrPendingProjectionOnResume = false;
            startVocalRemovalCapture();
        }
        updateVocalRemovalUi();
    }

    /** Root capture first (no consent dialog, works on Spotify); MediaProjection consent only if it is unavailable. */
    private void startVocalRemovalCapture() {
        stopMusicBridgeForVocalRemoval();
        // Start mediaPlayback FGS immediately while MainActivity is still in the foreground (avoids Android 12/13 BAL block).
        vrRootForeground = true;
        KaraokeService.startForMediaReplay(this, activeConfig.shortSummary());
        if (!vocalRemover.startWithRootCapture(Math.round(vocalRemovalPct), spotifyLevelPct, karaokeOn)) {
            vrRootForeground = false;
            KaraokeService.stopMediaReplay(this);
            requestVocalRemovalProjection();
        }
    }

    private void stopMusicBridgeForVocalRemoval() {
        if (musicBridge != null && (musicBridge.isRunning() || musicCaptureStarting)) {
            musicBridge.stop("vocal removal");
            toast("E3 Music Capture stopped (Vocal Removal uses the capture)");
        }
    }

    private void requestVocalRemovalProjection() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            toastLong("Vocal Removal needs the microphone/recording permission");
            ensurePermissions();
            setVocalRemovalSliderSilently(0f);
            return;
        }
        if (!activityResumed) {
            vrPendingProjectionOnResume = true;
            updateVocalRemovalUi();
            return;
        }
        stopMusicBridgeForVocalRemoval();
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            toastLong("MediaProjection not available");
            setVocalRemovalSliderSilently(0f);
            return;
        }
        try {
            vrProjectionResultReceived = false;
            vrPendingProjectionOnResume = false;
            vrProjectionPending = true;
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_VR_PROJECTION);
        } catch (Exception e) {
            vrProjectionPending = false;
            toastLong("Cannot request capture: " + e.getMessage());
            setVocalRemovalSliderSilently(0f);
        }
        updateVocalRemovalUi();
    }

    private void onVocalRemovalProjectionResult(int resultCode, Intent data) {
        vrProjectionResultReceived = true;
        mainHandler.removeCallbacks(vrProjectionGraceCheck);
        if (resultCode != RESULT_OK || data == null) {
            vrProjectionPending = false;
            toastLong("Vocal Removal needs the audio-capture permission");
            setVocalRemovalSliderSilently(0f);
            return;
        }
        if (vocalRemovalPct <= 0f) { // slider went back to 0 while the consent dialog was up
            vrProjectionPending = false;
            updateVocalRemovalUi();
            return;
        }
        // Android requires a foreground service of type mediaProjection BEFORE getMediaProjection().
        KaraokeService.startForProjection(this, activeConfig.shortSummary());
        final long deadline = System.currentTimeMillis() + 3000;
        final Intent resultData = new Intent(data);
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (!vrProjectionPending) return; // cancelled (panic / E3 / destroy)
                if (!KaraokeService.isProjectionForeground()) {
                    if (System.currentTimeMillis() < deadline) {
                        mainHandler.postDelayed(this, 50);
                        return;
                    }
                    vrProjectionPending = false;
                    if (musicBridge == null || !musicBridge.isRunning()) KaraokeService.stopProjection(MainActivity.this);
                    toastLong("Vocal Removal: projection service did not start");
                    setVocalRemovalSliderSilently(0f);
                    return;
                }
                startVocalRemoval(resultCode, resultData);
            }
        });
    }

    private void startVocalRemoval(int resultCode, Intent data) {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        MediaProjection mp = null;
        try {
            if (mpm != null) mp = mpm.getMediaProjection(resultCode, data);
        } catch (Exception e) {
            Log.e("DUDU_VR", "getMediaProjection failed (projection FGS=" + KaraokeService.isProjectionForeground() + ")", e);
        }
        boolean ok = mp != null && vocalRemover.start(mp, vocalRemovalPct, effectiveVrMusicLevelPct());
        vrProjectionPending = false;
        if (!ok) {
            if (musicBridge == null || !musicBridge.isRunning()) KaraokeService.stopProjection(this);
            toastLong("Vocal Removal failed: " + (mp == null ? "no MediaProjection" : vocalRemover.getStatus()));
            setVocalRemovalSliderSilently(0f);
        }
        updateVocalRemovalUi();
    }

    private void updateVocalRemovalUi() {
        String st = vocalRemover != null ? vocalRemover.getStatus() : "OFF";
        if (vrDiagTv != null) {
            vrDiagTv.setText("Vocal Removal: " + (vocalRemover != null ? vocalRemover.statusSummary() : "OFF")
                + (VocalRemoverSession.hasPendingMuteRestore(this)
                    ? "  · journal: " + VocalRemoverSession.getPendingMutedPackage(this) + " muted" : ""));
        }
        if (simpleVrStatusTv == null) return;
        String txt;
        int col;
        if (vrProjectionPending) {
            txt = "ALLOW CAPTURE…";
            col = UiKit.AMBER;
        } else if (vrPendingProjectionOnResume && vocalRemovalPct > 0f) {
            txt = "TAP TO ALLOW…";
            col = UiKit.AMBER;
        } else if (st.startsWith("ACTIVE")) {
            txt = "ACTIVE";
            col = UiKit.GREEN;
        } else if (st.startsWith("MONO")) {
            txt = "MONO BYPASS";
            col = UiKit.AMBER;
        } else if (st.startsWith("STARTING") || st.startsWith("CONNECTING")
            || (st.startsWith("WAITING") && vrRootForeground && vocalRemover != null
                && vocalRemover.isRunning() && !vocalRemover.isRootCaptureLive())) {
            txt = "CONNECTING…";
            col = UiKit.AMBER;
        } else if (st.startsWith("WAITING") || st.startsWith("PLAY")) {
            txt = "PLAY MUSIC…";
            col = UiKit.AMBER;
        } else if (st.startsWith("MUTING")) {
            txt = "STARTING…";
            col = UiKit.AMBER;
        } else if (st.startsWith("ERROR") && vocalRemovalPct > 0f) {
            txt = st.toLowerCase(Locale.US).contains("no music") ? "NO MUSIC · RETRY" : "ERR · RETRY";
            col = UiKit.RED;
        } else if (vocalRemovalPct > 0f) {
            txt = "RELEASE TO START";
            col = UiKit.AMBER;
        } else {
            txt = "OFF";
            col = UiKit.SUBTEXT;
        }
        simpleVrStatusTv.setText(txt);
        simpleVrStatusTv.setTextColor(col);
    }

    private void forceRestoreMusicAudio() {
        setVocalRemovalSliderSilently(0f);
        vrProjectionPending = false;
        vrPendingProjectionOnResume = false;
        vrProjectionResultReceived = false;
        mainHandler.removeCallbacks(vrProjectionGraceCheck);
        toast("Restoring Spotify / YouTube audio...");
        VocalRemoverSession.forceRestoreAllAsync(this, (ok, msg) -> {
            toast((ok ? "Music audio restored: " : "Restore incomplete: ") + msg);
            updateVocalRemovalUi();
        });
    }

    // ==================== E3 MUSIC CAPTURE (AudioPlaybackCapture -> USB OUT / DUDU7 AUX) ====================

    private void onMusicCaptureClicked() {
        if (musicBridge == null || musicCaptureStarting) return;
        if (musicBridge.isRunning()) {
            musicBridge.stop("user");
            return;
        }
        if (vocalRemover != null && (vocalRemover.isRunning() || vrProjectionPending || vrPendingProjectionOnResume)) {
            setVocalRemovalSliderSilently(0f);
            vrProjectionPending = false;
            vrPendingProjectionOnResume = false;
            vrProjectionResultReceived = false;
            mainHandler.removeCallbacks(vrProjectionGraceCheck);
            vocalRemover.stop("E3 music capture");
            toast("Vocal Removal turned OFF (E3 Music Capture uses the same capture)");
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ensurePermissions();
            return;
        }
        if (activeConfig.backend != EngineConfig.BACKEND_USB_UAC_DUPLEX) {
            toast("Note: captured music is only mixed into the USB Dup (E3) output");
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) { toast("MediaProjection not available"); return; }
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION);
        } catch (Exception e) {
            toast("Cannot request capture: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VR_PROJECTION) {
            onVocalRemovalProjectionResult(resultCode, data);
            return;
        }
        if (requestCode != REQ_MEDIA_PROJECTION) return;
        if (resultCode != RESULT_OK || data == null) {
            toast("Music capture permission denied");
            return;
        }
        // Android requires a foreground service of type mediaProjection BEFORE getMediaProjection().
        musicCaptureStarting = true;
        updateMusicCaptureUi();
        KaraokeService.startForProjection(this, activeConfig.shortSummary());
        final long deadline = System.currentTimeMillis() + 3000;
        final Intent resultData = new Intent(data);
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (!KaraokeService.isProjectionForeground() && System.currentTimeMillis() < deadline) {
                    mainHandler.postDelayed(this, 50);
                    return;
                }
                startMusicCapture(resultCode, resultData);
            }
        });
    }

    private void startMusicCapture(int resultCode, Intent data) {
        musicCaptureStarting = false;
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        MediaProjection mp = null;
        try {
            if (mpm != null) mp = mpm.getMediaProjection(resultCode, data);
        } catch (Exception e) {
            Log.e("DUDU_MUSIC", "getMediaProjection failed (projection FGS=" + KaraokeService.isProjectionForeground() + ")", e);
        }
        boolean ok = mp != null && musicBridge.start(mp);
        if (!ok) {
            KaraokeService.stopProjection(this);
            toast("Music capture failed: " + (mp == null ? "no MediaProjection" : musicBridge.getLastError()));
        } else {
            toast("Music capture ON → mixed into USB Dup (E3) output");
        }
        updateMusicCaptureUi();
    }

    private void updateMusicCaptureUi() {
        if (musicCaptureBtn == null) return;
        if (musicCaptureStarting) {
            musicCaptureBtn.setText("Music Capture (E3 AUX): starting...");
            return;
        }
        if (musicBridge != null && musicBridge.isRunning()) {
            float db = musicBridge.getMusicRmsDbfs();
            musicCaptureBtn.setText(String.format(Locale.US, "Music Capture (E3 AUX): ON  %.1f dBFS%s",
                db, db <= -90f ? " (silent)" : ""));
            musicCaptureBtn.setBackground(UiKit.roundedBg(this, db <= -90f ? UiKit.AMBER : UiKit.GREEN, UiKit.BORDER, 8));
            musicCaptureBtn.setTextColor(UiKit.BG);
        } else {
            musicCaptureBtn.setText("Music Capture (E3 AUX): OFF");
            musicCaptureBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, UiKit.BORDER, 8));
            musicCaptureBtn.setTextColor(UiKit.TEXT);
        }
    }

    private void updateLatencyBadge(double ms) {
        if (ms < 0) return;
        String tag;
        int col;
        if (ms < 20.0) { tag = "GREAT"; col = UiKit.GREEN; }
        else if (ms < 35.0) { tag = "OK"; col = UiKit.AMBER; }
        else if (ms < 70.0) { tag = "MASK"; col = 0xFFFF8A00; }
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
                if (a.optInt("usb_speed", 0) > 0) {
                    sb.append(String.format(Locale.US, "USB Speed/Int  spd=%d  period=%dus  %dx%d URBs (%s)\n",
                        a.optInt("usb_speed"), a.optInt("usb_period_us"),
                        a.optInt("usb_num_urbs"), a.optInt("usb_pkts_per_urb"),
                        a.optBoolean("usb_reap_in_cb") ? "RT-CB" : "Thread"));
                }
                sb.append(String.format(Locale.US, "ADPF Hint      %s\n", a.optBoolean("adpf_active") ? "ACTIVE" : "unavailable"));
            }
            if (rt != null) {
                sb.append("\nRUNTIME\n");
                sb.append(String.format(Locale.US, "Reported Lat:  in=%.1f ms (%s)  out=%.1f ms (%s)\n",
                    rt.optDouble("rep_in_ms", -1), rt.optString("ts_source_in"),
                    rt.optDouble("rep_out_ms", -1), rt.optString("ts_source_out")));
                sb.append(String.format(Locale.US, "XRuns:         in=%d  out=%d\n", rt.optInt("xruns_in"), rt.optInt("xruns_out")));
                sb.append(String.format(Locale.US, "Ring / Servo:  fill=%.1f ms  margin=%.1f ms  %+.1f ppm\n",
                    rt.optDouble("ring_fill_ms", 0), rt.optDouble("ring_margin_ms", 1), rt.optDouble("drift_ppm", 0)));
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
        int prevInId = activeConfig.inDeviceId;
        int prevOutId = activeConfig.outDeviceId;
        List<String> inNames = new ArrayList<>();
        inDeviceIds.clear();
        inNames.add("Default Input");
        inDeviceIds.add(0);
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            inNames.add("id=" + d.getId() + " " + AudioDiagnostics.deviceTypeName(d.getType()) + " (" + d.getProductName() + ")");
            inDeviceIds.add(d.getId());
        }
        inDeviceSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, inNames));
        int inSel = inDeviceIds.indexOf(prevInId);
        if (inSel >= 0) inDeviceSpinner.setSelection(inSel, false);

        List<String> outNames = new ArrayList<>();
        outDeviceIds.clear();
        outNames.add("Default Output");
        outDeviceIds.add(0);
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            outNames.add("id=" + d.getId() + " " + AudioDiagnostics.deviceTypeName(d.getType()) + " (" + d.getProductName() + ")");
            outDeviceIds.add(d.getId());
        }
        outDeviceSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, outNames));
        int outSel = outDeviceIds.indexOf(prevOutId);
        if (outSel >= 0) outDeviceSpinner.setSelection(outSel, false);

        // Direct USB Audio picker (sorted by mic suitability score; tracked by device path so duplicates work!)
        String prevName1 = selectedUsbDevice != null ? selectedUsbDevice.getDeviceName() : null;
        String prevName2 = selectedUsbDevice2 != null ? selectedUsbDevice2.getDeviceName() : null;
        usbAudioDevices.clear();
        usbAudioDevices.addAll(usbHelper.listAudioDevices());
        List<String> usbNames = new ArrayList<>();
        selectedUsbDevice = null;
        if (usbAudioDevices.isEmpty()) {
            usbNames.add("(No USB Audio device attached)");
        } else {
            String saved = usbHelper.getPreferredDeviceKey();
            for (UsbDevice d : usbAudioDevices) {
                String path = d.getDeviceName();
                String shortPort = path.length() > 3 ? "#" + path.substring(path.length() - 3) : path;
                usbNames.add(String.format(Locale.US, "[score %d] %s %s (%s) %s",
                    usbHelper.scoreDevice(d, saved),
                    d.getProductName() != null ? d.getProductName() : "USB Audio",
                    shortPort,
                    UsbAudioHelper.deviceKey(d),
                    usbHelper.hasPermission(d) ? "[PERM OK]" : "[TAP GRANT]"));
                if (prevName1 != null && path.equals(prevName1)) selectedUsbDevice = d;
            }
            if (selectedUsbDevice == null) selectedUsbDevice = usbAudioDevices.get(0);
        }
        usbDeviceSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, usbNames));
        if (selectedUsbDevice != null) {
            int idx1 = usbAudioDevices.indexOf(selectedUsbDevice);
            if (idx1 >= 0) usbDeviceSpinner.setSelection(idx1, false);
        }

        // Secondary USB Audio picker (any distinct port other than primary)
        usbAudioDevices2.clear();
        List<String> usb2Names = new ArrayList<>();
        usb2Names.add("Off (1 USB Mic)");
        selectedUsbDevice2 = null;
        if (selectedUsbDevice != null) {
            String primName = selectedUsbDevice.getDeviceName();
            for (UsbDevice d : usbAudioDevices) {
                if (d.getDeviceName().equals(primName)) continue;
                usbAudioDevices2.add(d);
                String path = d.getDeviceName();
                String shortPort = path.length() > 3 ? "#" + path.substring(path.length() - 3) : path;
                usb2Names.add(String.format(Locale.US, "%s %s (%s) %s",
                    d.getProductName() != null ? d.getProductName() : "USB Audio",
                    shortPort,
                    UsbAudioHelper.deviceKey(d),
                    usbHelper.hasPermission(d) ? "[PERM OK]" : "[NEED PERM]"));
                if (prevName2 != null && path.equals(prevName2)) selectedUsbDevice2 = d;
            }
            if (selectedUsbDevice2 == null && mic2Enabled && !usbAudioDevices2.isEmpty()) {
                selectedUsbDevice2 = usbHelper.pickSecondaryMicDevice(selectedUsbDevice);
            }
        }
        if (usbDevice2Spinner != null) {
            suppressUsb2Spinner = true;
            try {
                usbDevice2Spinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, usb2Names));
                int sel2 = selectedUsbDevice2 != null ? (usbAudioDevices2.indexOf(selectedUsbDevice2) + 1) : 0;
                usbDevice2Spinner.setSelection(Math.max(0, sel2), false);
            } finally {
                suppressUsb2Spinner = false;
            }
        }
        updateSimpleMic2Visibility();
        pushVocalParams();

        usbLabStatusTv.setText(usbHelper.buildDiagnosticSummary());
        if (liveDoctorTv != null) liveDoctorTv.setText(usbHelper.buildDoctorBanner());
        refreshSimpleUsbBanner();
        refreshStatusPill();
    }

    private void requestSelectedUsbPermission() {
        UsbDevice d = (selectedUsbDevice != null) ? selectedUsbDevice : usbHelper.pickBestMicDevice();
        if (d == null) {
            toast("No USB Audio device detected. Plug a USB mic or USB DAC.");
            return;
        }
        usbHelper.requestPermission(d);
    }

    private void toggleAk7739Bypass() {
        if (!dspClient.isConnected()) { toast("com.syu.ms.sound not connected (not on DUDU7?)"); return; }
        if (dspClient.isNeutralActive()) {
            dspClient.restoreBackup(() -> {
                activeConfig.ak7739Bypass = false;
                akBypassBtn.setText("AK7739: Normal");
                akBypassBtn.setBackground(UiKit.roundedBg(this, UiKit.PANEL_ALT, 0, 10));
                akBypassBtn.setTextColor(UiKit.TEXT);
                toast("AK7739 Time Alignment restored");
            });
        } else {
            dspClient.applyNeutralMinLatency(() -> {
                activeConfig.ak7739Bypass = true;
                akBypassBtn.setText("AK7739: TA override");
                akBypassBtn.setBackground(UiKit.roundedBg(this, UiKit.AMBER, 0, 10));
                akBypassBtn.setTextColor(UiKit.BG);
                toast("AK7739 TA=0 applied (Time Alignment only)");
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
                    org.json.JSONArray actRec = j.optJSONArray("active_recordings");
                    int bgRec = actRec != null ? actRec.length() : 0;
                    diagChipsTv.setText(String.format(Locale.US,
                        "LOW_LATENCY:%s  MMAP_SVC:%s  BG_MIC:%d  USB_HOST:%s  |  Native: %s Hz / %s fr",
                        f.optBoolean("low_latency") ? "YES" : "NO",
                        f.optBoolean("aaudio_mmap_service") ? "YES" : "NO",
                        bgRec,
                        f.optBoolean("usb_host") ? "YES" : "NO",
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

        List<SweepRunner.SweepRow> okRows = new ArrayList<>();
        for (SweepRunner.SweepRow r : sweepRows) if (r.ok) okRows.add(r);
        okRows.sort((a, b) -> Double.compare(a.medianRtMs, b.medianRtMs));
        for (int i = 0; i < Math.min(5, okRows.size()); i++) {
            SweepRunner.SweepRow r = okRows.get(i);
            quickConfigs.add(r.config.copy());
            quickLabels.add(String.format(Locale.US, "★ %.0fms %s (%s)", r.medianRtMs, r.id, r.label));
        }

        EngineConfig pUsb = activeConfig.copy();
        pUsb.backend = EngineConfig.BACKEND_USB_UAC_TO_AAUDIO;
        quickConfigs.add(pUsb);
        quickLabels.add("Direct USB UAC → Car Speakers (WaveEditor bypass)");

        EngineConfig p1 = activeConfig.copy();
        p1.backend = EngineConfig.BACKEND_AAUDIO;
        quickConfigs.add(p1);
        quickLabels.add("AAudio Excl · VOICE_PERF · GAME");

        EngineConfig p2 = activeConfig.copy();
        p2.backend = EngineConfig.BACKEND_AAUDIO;
        p2.topology = EngineConfig.TOPO_FULL_DUPLEX;
        quickConfigs.add(p2);
        quickLabels.add("AAudio Full-Duplex (1-CB)");

        EngineConfig p4 = activeConfig.copy();
        p4.backend = EngineConfig.BACKEND_OPENSL;
        quickConfigs.add(p4);
        quickLabels.add("OpenSL ES Fast (native burst)");

        EngineConfig p5 = activeConfig.copy();
        p5.backend = EngineConfig.BACKEND_JAVA_FAST;
        quickConfigs.add(p5);
        quickLabels.add("Java AudioTrack LL + AudioRecord");

        suppressQuickSpinner = true;
        quickEngineSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, quickLabels));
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
        activeConfig.openSlStreamType = src.openSlStreamType;
        activeConfig.format = src.format;
        activeConfig.inChannels = src.inChannels;
        activeConfig.outChannels = src.outChannels;
        activeConfig.inputChannelMode = src.inputChannelMode;
        activeConfig.bufferBursts = src.bufferBursts;
        activeConfig.bufferFrames = src.bufferFrames;
        activeConfig.exactBufferBursts = src.exactBufferBursts;
        activeConfig.inDeviceId = src.inDeviceId;
        activeConfig.outDeviceId = src.outDeviceId;
        activeConfig.ringMarginMs = src.ringMarginMs;
        activeConfig.usbReapInCallback = src.usbReapInCallback;
        headerEngineTv.setText(activeConfig.shortSummary());
    }

    private static int parseIntProp(AudioManager am, String key, int def) {
        try {
            String v = am.getProperty(key);
            return v != null ? Integer.parseInt(v) : def;
        } catch (Exception e) { return def; }
    }

    @Override
    public void onDspConnectionChanged(boolean connected) {
        if (diagDspTv != null) {
            diagDspTv.setText(connected ? "AK7739 / com.syu.ms: CONNECTED" : "AK7739 / com.syu.ms: not available");
        }
        if (simpleSpeakerZoneWrap != null) {
            simpleSpeakerZoneWrap.setVisibility(connected ? View.VISIBLE : View.GONE);
        }
        if (connected && carMode != null) {
            carMode.recoverIfNeeded();
            refreshCarModeUi();
        }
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

    private void toastLong(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
