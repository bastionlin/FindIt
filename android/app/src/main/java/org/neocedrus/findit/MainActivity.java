package org.neocedrus.findit;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.sqlite.SQLiteException;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.SpeechRecognizer;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.view.WindowCompat;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends ComponentActivity {
    private static final String DEFAULT_URL = "http://127.0.0.1:8765";
    private static final String MODE_AUTO = "auto";
    private static final String MODE_OFFLINE = "offline";
    private static final String MODE_SERVER = "server";
    private static final long VOICE_GAP = 7500;
    private static final long MANUAL_VOICE_TIMEOUT = 15000;
    private static final float[] SPEECH_RATES = {.80f, 1f, 1.20f};
    private static final String VOICE_EXAMPLES = "Say “find my keys”, “stop searching”, “last seen keys”, or “repeat guidance”.";

    private enum SessionMode { IDLE, SEARCH, SWEEP, ENROLL }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService networkWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService storageWorker = Executors.newSingleThreadExecutor();
    private final Map<String, String> sweepFound = new LinkedHashMap<>();
    private final Set<String> sweepAnnounced = new HashSet<>();

    private FindItView views;
    private SpeechControls speech;
    private CameraScanner camera;
    private PhoneMotion motion;
    private ObservationStore sightings;
    private OfflineDetector offlineDetector;
    private SharedPreferences prefs;
    private AccessibilityManager accessibility;
    private VisionClient.Settings connection;
    private VisionClient.Call pendingCall;
    private ActivityResultLauncher<String> cameraPermission;
    private ActivityResultLauncher<String> micPermission;

    private List<ObservationStore.EnrolledItem> enrolledCache = List.of();
    private ObservationStore.EnrolledItem activeEnrolled;
    private SessionMode sessionMode = SessionMode.IDLE;
    private String detectionMode = MODE_AUTO;
    private String pendingTarget = "";
    private String pendingSweepRoom;
    private String pendingEnrollName = "";
    private String activeTarget = "";
    private String activeRoom = "";
    private String enrollingName = "";
    private String lastSignal = "";
    private String lastContext;
    private String spokenKey = "";
    private String title = "Ready to search";
    private String detail = "Say “Find my keys”, tap a preset, or enter an object name.";
    private float[] lastSampleOrientation;
    private long lastSpokenAt;
    private long lastSavedAt;
    private long nextVoiceAt;
    private long serverUnavailableUntil;
    private long lastRoundTripMs;
    private int generation;
    private int failures;
    private int consecutiveNotFound;
    private boolean foreground;
    private boolean announceGuidance;
    private boolean handsFree;
    private boolean vibrateGuidance;
    private int speechSpeed;
    private boolean showOverlay;
    private boolean smartZoom;
    private boolean manualZoomOverride;
    private boolean activeOfflineFallback;
    private boolean listenAfterGrant;
    private boolean listeningManually;
    private Runnable pendingScan;
    private final Runnable voiceTimeout = this::finishListeningTimeout;
    private final Runnable voiceTicker = this::checkVoiceWindow;
    private final AccessibilityManager.TouchExplorationStateChangeListener screenReaderChanged = enabled -> {
        if (!prefs.contains("spoken")) {
            announceGuidance = !enabled;
            if (enabled) speech.stopSpeech();
            renderFeedback();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        prefs = getSharedPreferences("findit", MODE_PRIVATE);
        accessibility = getSystemService(AccessibilityManager.class);
        announceGuidance = prefs.getBoolean("spoken", !accessibility.isTouchExplorationEnabled());
        handsFree = prefs.getBoolean("hands_free", false);
        vibrateGuidance = prefs.getBoolean("vibrate_guidance", true);
        speechSpeed = Math.max(0, Math.min(SPEECH_RATES.length - 1, prefs.getInt("speech_speed", 1)));
        showOverlay = prefs.getBoolean("show_overlay", true);
        smartZoom = prefs.getBoolean("smart_zoom", true);
        detectionMode = prefs.getString("detection_mode", MODE_AUTO);
        if (!MODE_AUTO.equals(detectionMode) && !MODE_OFFLINE.equals(detectionMode) && !MODE_SERVER.equals(detectionMode)) {
            detectionMode = MODE_AUTO;
        }

        views = new FindItView(this);
        setContentView(views.root);
        views.target.setText(prefs.getString("target", ""));
        camera = new CameraScanner(this, views.preview, storageWorker);
        speech = new SpeechControls(this, this::renderFeedback);
        speech.setSpeechRate(SPEECH_RATES[speechSpeed]);
        accessibility.addTouchExplorationStateChangeListener(screenReaderChanged);
        motion = new PhoneMotion(this);
        sightings = new ObservationStore(getApplicationContext());
        offlineDetector = new OfflineDetector(getApplicationContext());

        cameraPermission = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            String target = pendingTarget;
            String sweepRoom = pendingSweepRoom;
            String enrollName = pendingEnrollName;
            pendingTarget = "";
            pendingSweepRoom = null;
            pendingEnrollName = "";
            if (!foreground) return;
            if (!granted) {
                show("Camera permission needed",
                        "Allow camera access in Android settings to use FindIt.", "camera-permission", true);
                return;
            }
            if (!enrollName.isEmpty()) beginEnroll(enrollName);
            else if (sweepRoom != null) startSweep(sweepRoom);
            else if (!target.isEmpty()) startSearch(target);
        });
        micPermission = registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            boolean startListening = listenAfterGrant;
            listenAfterGrant = false;
            if (!foreground) return;
            if (granted && startListening) listen(true);
            if (!granted) show("Microphone permission needed",
                    "Allow microphone access in Android settings or enter an object name.", "mic-permission", true);
        });

        views.voice.setOnClickListener(v -> activateVoice());
        views.readStatus.setOnClickListener(v -> repeatGuidance());
        views.find.setOnClickListener(v -> startSearch(enteredTarget()));
        views.stop.setOnClickListener(v -> stopWithFeedback());
        views.sweep.setOnClickListener(v -> promptRoomSweep());
        views.lastSeen.setOnClickListener(v -> lastSeen(enteredTarget()));
        views.savedItems.setOnClickListener(v -> openSavedItems());
        views.enroll.setOnClickListener(v -> promptEnroll(enteredTarget()));
        views.pinPreset.setOnClickListener(v -> togglePinPreset(enteredTarget()));
        views.modeBadge.setOnClickListener(v -> cycleDetectionMode());
        views.zoomButton.setOnClickListener(v -> toggleManualZoom());
        views.captureRef.setOnClickListener(v -> captureReferencePhoto());
        views.cancelEnroll.setOnClickListener(v -> stopWithFeedback());
        views.connection.setOnClickListener(v -> openSettings());
        views.target.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            startSearch(enteredTarget());
            return true;
        });

        views.searching(false, false);
        views.enrolling(false);
        updateModeBadge();
        refreshPresetsAndEnrolled();
        renderFeedback();
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        main.postDelayed(voiceTicker, 1000);
    }

    @Override
    protected void onStop() {
        foreground = false;
        main.removeCallbacks(voiceTicker);
        boolean wasActive = sessionMode != SessionMode.IDLE;
        stopSession();
        if (wasActive) show("Search paused", "Start the search again when you’re ready.", "", false);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        accessibility.removeTouchExplorationStateChangeListener(screenReaderChanged);
        speech.close();
        storageWorker.execute(() -> {
            offlineDetector.close();
            sightings.close();
        });
        storageWorker.shutdown();
        networkWorker.shutdown();
        super.onDestroy();
    }

    private String enteredTarget() {
        return Guidance.cleanObject(views.target.getText().toString());
    }

    private void refreshPresetsAndEnrolled() {
        storageWorker.execute(() -> {
            List<String> presets = sightings.presets(prefs);
            List<ObservationStore.EnrolledItem> enrolled = sightings.enrolledItems();
            List<String> combined = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            Set<String> enrolledNames = new HashSet<>();
            for (ObservationStore.EnrolledItem item : enrolled) {
                String lower = item.name().toLowerCase(Locale.ROOT);
                enrolledNames.add(lower);
                if (seen.add(lower)) combined.add(item.name());
            }
            for (String preset : presets) {
                if (seen.add(preset.toLowerCase(Locale.ROOT))) combined.add(preset);
            }
            main.post(() -> {
                enrolledCache = enrolled;
                views.setPresets(combined, enrolledNames, new FindItView.PresetListener() {
                    @Override
                    public void onSelect(String item) {
                        views.target.setText(item);
                        startSearch(item);
                    }

                    @Override
                    public void onLongPress(String item) {
                        showPresetActions(item);
                    }
                });
            });
        });
    }

    private void showPresetActions(String item) {
        String[] actions = {"Search for " + item, "Enroll reference photo", "Remove from presets"};
        new AlertDialog.Builder(this)
                .setTitle(item)
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        views.target.setText(item);
                        startSearch(item);
                    } else if (which == 1) {
                        promptEnroll(item);
                    } else {
                        storageWorker.execute(() -> {
                            sightings.removePreset(item);
                            main.post(() -> {
                                refreshPresetsAndEnrolled();
                                show("Preset removed", item + " was removed from quick picks.", "preset-removed", true);
                            });
                        });
                    }
                })
                .show();
    }

    private void togglePinPreset(String target) {
        if (target.isEmpty()) {
            show("Enter an item", "Type an item name before pinning it to quick picks.", "empty-pin", true);
            return;
        }
        storageWorker.execute(() -> {
            List<String> existing = sightings.presets(prefs);
            boolean present = false;
            for (String p : existing) {
                if (p.equalsIgnoreCase(target)) {
                    present = true;
                    break;
                }
            }
            if (present) sightings.removePreset(target);
            else sightings.addPreset(target);
            boolean added = !present;
            main.post(() -> {
                refreshPresetsAndEnrolled();
                show(added ? "Pinned preset" : "Unpinned preset",
                        target + (added ? " added to quick picks." : " removed from quick picks."),
                        "preset-toggle", true);
            });
        });
    }

    private void cycleDetectionMode() {
        if (MODE_AUTO.equals(detectionMode)) detectionMode = MODE_OFFLINE;
        else if (MODE_OFFLINE.equals(detectionMode)) detectionMode = MODE_SERVER;
        else detectionMode = MODE_AUTO;
        serverUnavailableUntil = 0;
        activeOfflineFallback = MODE_OFFLINE.equals(detectionMode);
        prefs.edit().putString("detection_mode", detectionMode).apply();
        updateModeBadge();
        String description = switch (detectionMode) {
            case MODE_OFFLINE -> "On-device offline mode selected. Searches run directly on this phone.";
            case MODE_SERVER -> "Server-only mode selected. Requires the FindIt computer.";
            default -> "Auto mode selected. Uses FindIt server when available and falls back offline.";
        };
        show("Detection mode: " + modeDisplayName(), description, "mode-change", true);
    }

    private String modeDisplayName() {
        if (MODE_OFFLINE.equals(detectionMode)) return "Offline";
        if (MODE_SERVER.equals(detectionMode)) return "Server";
        return activeOfflineFallback ? "Auto (Offline)" : "Auto";
    }

    private void updateModeBadge() {
        views.setModeBadge(modeDisplayName());
    }

    private VisionClient.Settings parseSettingsForCurrentMode() {
        String url = prefs.getString("url", DEFAULT_URL);
        String code = prefs.getString("access_code", "");
        if (MODE_OFFLINE.equals(detectionMode)) {
            try {
                return VisionClient.Settings.parse(url, code);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return VisionClient.Settings.parse(url, code);
    }

    private void startSearch(String target) {
        if (target.isEmpty()) {
            show("Choose an object", "Say an object name or enter one in the search field.", "empty-target", true);
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingTarget = target;
            pendingSweepRoom = null;
            pendingEnrollName = "";
            cameraPermission.launch(Manifest.permission.CAMERA);
            return;
        }
        VisionClient.Settings settings;
        try {
            settings = parseSettingsForCurrentMode();
        } catch (IllegalArgumentException error) {
            if (MODE_AUTO.equals(detectionMode)) {
                settings = null;
            } else {
                show("Check connection settings", error.getMessage(), "connection-settings", true);
                return;
            }
        }

        stopSession();
        connection = settings;
        sessionMode = SessionMode.SEARCH;
        activeTarget = target;
        activeEnrolled = findEnrolledInCache(target);
        consecutiveNotFound = 0;
        manualZoomOverride = false;
        lastRoundTripMs = 0;
        lastSampleOrientation = null;
        activeOfflineFallback = MODE_OFFLINE.equals(detectionMode)
                || (MODE_AUTO.equals(detectionMode) && (settings == null || SystemClock.elapsedRealtime() < serverUnavailableUntil));
        updateModeBadge();

        views.target.setText(target);
        views.target.clearFocus();
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(views.target.getWindowToken(), 0);
        prefs.edit().putString("target", target).apply();
        showCameraPanel();
        int id = generation;
        motion.start();
        nextVoiceAt = SystemClock.elapsedRealtime() + VOICE_GAP;

        if (activeEnrolled != null && !activeEnrolled.synced() && settings != null && !activeOfflineFallback) {
            syncEnrolledToServer(settings, activeEnrolled);
        }

        String modeNote = activeOfflineFallback ? " (on-device offline)" : "";
        show("Searching for " + target, "Slowly pan your phone to scan the area" + modeNote + ".", "starting", true);
        camera.start(new CameraScanner.Callback() {
            @Override
            public void ready() {
                if (id != generation) return;
                views.searching(true, true);
                views.setZoom(camera.hasZoom(), camera.zoomRatio());
                scheduleScan(id, activeOfflineFallback ? 450 : 750);
            }

            @Override
            public void failed() {
                if (id != generation) return;
                stopSession();
                show("Camera unavailable", "Close other apps using the camera and try again.", "camera-error", true);
            }
        });
    }

    private void promptRoomSweep() {
        String[] rooms = {"Quick sweep (no room label)", "Living room", "Kitchen", "Bedroom", "Office", "Custom room name…"};
        new AlertDialog.Builder(this)
                .setTitle("Room sweep")
                .setItems(rooms, (d, which) -> {
                    if (which == 0) startSweep("");
                    else if (which < 5) startSweep(rooms[which]);
                    else {
                        EditText input = new EditText(this);
                        input.setHint("e.g. Hallway");
                        input.setSingleLine(true);
                        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(60)});
                        new AlertDialog.Builder(this)
                                .setTitle("Room name")
                                .setView(input)
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Start sweep", (dialog, btn) -> startSweep(input.getText().toString().trim()))
                                .show();
                    }
                })
                .show();
    }

    private void startSweep(String room) {
        String cleanRoom = room == null ? "" : room.trim();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingSweepRoom = cleanRoom;
            pendingTarget = "";
            pendingEnrollName = "";
            cameraPermission.launch(Manifest.permission.CAMERA);
            return;
        }
        VisionClient.Settings settings;
        try {
            settings = parseSettingsForCurrentMode();
        } catch (IllegalArgumentException error) {
            if (MODE_AUTO.equals(detectionMode)) settings = null;
            else {
                show("Check connection settings", error.getMessage(), "connection-settings", true);
                return;
            }
        }

        stopSession();
        connection = settings;
        sessionMode = SessionMode.SWEEP;
        activeRoom = cleanRoom;
        sweepFound.clear();
        sweepAnnounced.clear();
        consecutiveNotFound = 0;
        manualZoomOverride = false;
        lastRoundTripMs = 0;
        lastSampleOrientation = null;
        activeOfflineFallback = MODE_OFFLINE.equals(detectionMode)
                || (MODE_AUTO.equals(detectionMode) && (settings == null || SystemClock.elapsedRealtime() < serverUnavailableUntil));
        updateModeBadge();

        showCameraPanel();
        int id = generation;
        motion.start();
        nextVoiceAt = SystemClock.elapsedRealtime() + VOICE_GAP;

        if (settings != null && !activeOfflineFallback) {
            for (ObservationStore.EnrolledItem item : enrolledCache) {
                if (!item.synced()) syncEnrolledToServer(settings, item);
            }
        }

        String roomLabel = cleanRoom.isEmpty() ? "" : " in " + cleanRoom;
        show("Sweeping room" + roomLabel, "Slowly pan across surfaces to remember belongings.", "sweep-start", true);
        camera.start(new CameraScanner.Callback() {
            @Override
            public void ready() {
                if (id != generation) return;
                views.searching(true, true);
                views.setZoom(camera.hasZoom(), camera.zoomRatio());
                scheduleScan(id, 650);
            }

            @Override
            public void failed() {
                if (id != generation) return;
                stopSession();
                show("Camera unavailable", "Close other apps using the camera and try again.", "camera-error", true);
            }
        });
    }

    private void promptEnroll(String suggestedName) {
        String clean = Guidance.cleanObject(suggestedName == null ? "" : suggestedName);
        if (!clean.isEmpty()) {
            beginEnroll(clean);
            return;
        }
        EditText input = new EditText(this);
        input.setHint("e.g. my black wallet");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(100)});
        new AlertDialog.Builder(this)
                .setTitle("Enroll reference photo")
                .setMessage("Enter the name of your belonging, then point the camera at it.")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Continue", (d, w) -> {
                    String name = Guidance.cleanObject(input.getText().toString());
                    if (name.isEmpty()) {
                        show("Choose an item name", "Enter an object name to enroll.", "enroll-empty", true);
                    } else {
                        beginEnroll(name);
                    }
                })
                .show();
    }

    private void beginEnroll(String itemName) {
        String cleanName = Guidance.cleanObject(itemName);
        if (cleanName.isEmpty()) {
            promptEnroll("");
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingEnrollName = cleanName;
            pendingTarget = "";
            pendingSweepRoom = null;
            cameraPermission.launch(Manifest.permission.CAMERA);
            return;
        }
        VisionClient.Settings settings = null;
        try {
            settings = parseSettingsForCurrentMode();
        } catch (IllegalArgumentException ignored) {
            // Enrollment works offline too and syncs when connected.
        }

        stopSession();
        connection = settings;
        sessionMode = SessionMode.ENROLL;
        enrollingName = cleanName;
        views.target.setText(cleanName);
        showCameraPanel();
        views.enrolling(true);
        int id = generation;
        show("Enrolling " + cleanName, "Center it in front of the camera and tap Capture reference.", "enroll-ready", true);
        camera.start(new CameraScanner.Callback() {
            @Override
            public void ready() {
                if (id != generation) return;
                views.searching(true, true);
                views.setZoom(camera.hasZoom(), camera.zoomRatio());
            }

            @Override
            public void failed() {
                if (id != generation) return;
                stopSession();
                show("Camera unavailable", "Close other apps using the camera and try again.", "camera-error", true);
            }
        });
    }

    private void captureReferencePhoto() {
        if (sessionMode != SessionMode.ENROLL || enrollingName.isEmpty()) return;
        int id = generation;
        String name = enrollingName;
        VisionClient.Settings settings = connection;
        views.captureRef.setEnabled(false);
        show("Capturing reference", "Hold steady…", "enroll-capture", false);
        camera.frame(frame -> {
            if (id != generation) return;
            views.captureRef.setEnabled(true);
            if (frame == null || frame.jpeg() == null) {
                show("Capture failed", "Hold steady and try Capture reference again.", "enroll-retry", true);
                return;
            }
            byte[] jpeg = frame.jpeg();
            networkWorker.execute(() -> {
                float[] box = offlineDetector.autoEnrollBox(jpeg, name);
                boolean synced = false;
                String idSlug = ObservationStore.slugId(name);
                if (settings != null && !MODE_OFFLINE.equals(detectionMode)) {
                    try {
                        VisionClient.EnrollResult remote = new VisionClient.Call().enroll(settings, name, jpeg, null);
                        if (remote.box() != null) box = remote.box();
                        idSlug = remote.id();
                        synced = true;
                    } catch (IOException ignored) {
                        // Offline fallback: save locally and sync later.
                    }
                }
                float[] finalBox = box;
                boolean finalSynced = synced;
                String finalId = idSlug;
                float[] signature = offlineDetector.extractSignature(jpeg, finalBox);
                String imagePath = saveEnrolledImage(finalId, jpeg);
                long now = System.currentTimeMillis();
                ObservationStore.EnrolledItem item = new ObservationStore.EnrolledItem(
                        finalId,
                        name,
                        ObservationStore.key(name),
                        finalBox,
                        imagePath,
                        signature,
                        now,
                        finalSynced
                );
                storageWorker.execute(() -> {
                    sightings.saveEnrolled(item);
                    sightings.addPreset(name);
                    main.post(() -> {
                        if (id != generation) return;
                        stopSession();
                        refreshPresetsAndEnrolled();
                        String syncNote = finalSynced ? "Synced with server and saved offline."
                                : "Saved on this phone for offline and later server sync.";
                        show("Enrolled " + name, syncNote, "enroll-done", true);
                    });
                });
            });
        });
    }

    private String saveEnrolledImage(String id, byte[] jpeg) {
        try {
            File dir = new File(getFilesDir(), "enrolled");
            if (!dir.exists() && !dir.mkdirs()) return "";
            File out = new File(dir, id + ".jpg");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(jpeg);
            }
            return out.getAbsolutePath();
        } catch (IOException ignored) {
            return "";
        }
    }

    private void syncEnrolledToServer(VisionClient.Settings settings, ObservationStore.EnrolledItem item) {
        if (item.imagePath() == null || item.imagePath().isEmpty()) return;
        File file = new File(item.imagePath());
        if (!file.isFile()) return;
        networkWorker.execute(() -> {
            try {
                byte[] jpeg;
                try (var input = new FileInputStream(file); var output = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                    jpeg = output.toByteArray();
                }
                VisionClient.EnrollResult res = new VisionClient.Call().enroll(settings, item.name(), jpeg, item.box());
                storageWorker.execute(() -> {
                    sightings.markEnrolledSynced(item.id(), res.box());
                    main.post(this::refreshPresetsAndEnrolled);
                });
            } catch (IOException ignored) {
                // Keep unsynced until next reachable server check.
            }
        });
    }

    private ObservationStore.EnrolledItem findEnrolledInCache(String target) {
        String norm = ObservationStore.key(target);
        if (norm.isEmpty()) return null;
        for (ObservationStore.EnrolledItem item : enrolledCache) {
            if (item.id().equalsIgnoreCase(norm) || item.normalizedName().equals(norm)) return item;
        }
        OfflineVisionLogic.TargetSpec spec = OfflineVisionLogic.parseTarget(norm);
        if (spec.prompt() != null) {
            for (ObservationStore.EnrolledItem item : enrolledCache) {
                OfflineVisionLogic.TargetSpec itemSpec = OfflineVisionLogic.parseTarget(item.name());
                if (item.normalizedName().equals(spec.prompt())
                        || (itemSpec.prompt() != null && itemSpec.prompt().equals(spec.prompt()))) {
                    return item;
                }
            }
        }
        return null;
    }

    private Map<String, float[]> enrolledSignatureMap() {
        Map<String, float[]> map = new LinkedHashMap<>();
        for (ObservationStore.EnrolledItem item : enrolledCache) {
            if (item.signature() != null && item.signature().length == OfflineVisionLogic.SIGNATURE_LENGTH) {
                map.put(item.name(), item.signature());
            }
        }
        return map;
    }

    private void scheduleScan(int id, long delay) {
        if (pendingScan != null) main.removeCallbacks(pendingScan);
        pendingScan = () -> sample(id);
        main.postDelayed(pendingScan, delay);
    }

    private void sample(int id) {
        if (id != generation) return;
        if (sessionMode != SessionMode.SEARCH && sessionMode != SessionMode.SWEEP) return;
        if (!motion.steady()) {
            scheduleScan(id, 300);
            return;
        }
        float[] phonePosition = motion.position();
        int displayRotation = camera.rotation();
        SessionMode modeAtCapture = sessionMode;
        String target = activeTarget;
        String room = activeRoom;
        ObservationStore.EnrolledItem enrolled = activeEnrolled;
        VisionClient.Settings settings = connection;

        camera.frame(frame -> {
            if (id != generation) return;
            if (frame == null || frame.jpeg() == null) {
                retry(id, "Camera frame unavailable", "Hold the phone steady. Trying again.");
                return;
            }
            if (!motion.isCurrent(phonePosition) || camera.rotation() != displayRotation) {
                scheduleScan(id, 300);
                return;
            }
            boolean panned = motion.pannedSince(lastSampleOrientation, 10.0);
            long startedAt = SystemClock.elapsedRealtime();
            boolean tryOfflineFirst = MODE_OFFLINE.equals(detectionMode)
                    || (MODE_AUTO.equals(detectionMode)
                    && (settings == null || startedAt < serverUnavailableUntil));

            if (tryOfflineFirst) {
                runOfflineSample(id, modeAtCapture, target, room, enrolled, frame, phonePosition, displayRotation, panned, startedAt);
                return;
            }

            var call = new VisionClient.Call();
            pendingCall = call;
            networkWorker.execute(() -> {
                try {
                    if (modeAtCapture == SessionMode.SWEEP) {
                        var sweepRes = call.sweep(settings, frame.jpeg(), room);
                        main.post(() -> {
                            if (id != generation) return;
                            pendingCall = null;
                            lastRoundTripMs = SystemClock.elapsedRealtime() - startedAt;
                            if (activeOfflineFallback) {
                                activeOfflineFallback = false;
                                updateModeBadge();
                            }
                            if (motion.isCurrent(phonePosition) && camera.rotation() == displayRotation) {
                                lastSampleOrientation = phonePosition;
                                applySweepResult(id, sweepRes, frame.width(), frame.height(), false, panned);
                            } else {
                                show("Checking camera position", "Hold the phone steady briefly.", "movement", false);
                                scheduleScan(id, 450);
                            }
                        });
                    } else {
                        String enrolledId = enrolled != null && enrolled.synced() ? enrolled.id() : null;
                        var result = call.detect(settings, target, frame.jpeg(), enrolledId);
                        main.post(() -> {
                            if (id != generation) return;
                            pendingCall = null;
                            lastRoundTripMs = SystemClock.elapsedRealtime() - startedAt;
                            if (activeOfflineFallback) {
                                activeOfflineFallback = false;
                                updateModeBadge();
                            }
                            if (motion.isCurrent(phonePosition) && camera.rotation() == displayRotation) {
                                lastSampleOrientation = phonePosition;
                                applyObservation(id, result, frame.width(), frame.height(), false, panned);
                            } else {
                                show("Checking camera position", "Hold the phone steady briefly.", "movement", false);
                                scheduleScan(id, 450);
                            }
                        });
                    }
                } catch (VisionClient.Failure error) {
                    if (MODE_AUTO.equals(detectionMode) && !error.authOrClientError) {
                        markServerUnavailable(settings);
                        runOfflineOnWorker(id, modeAtCapture, target, room, enrolled, frame, phonePosition, displayRotation, panned, startedAt);
                        return;
                    }
                    main.post(() -> {
                        if (id != generation) return;
                        pendingCall = null;
                        if (error.stopSearch) {
                            stopSession();
                            show("Search stopped", error.getMessage(), "server-stop", true);
                        } else {
                            retry(id, "Vision service unavailable", error.getMessage());
                        }
                    });
                } catch (IOException error) {
                    if (MODE_AUTO.equals(detectionMode)) {
                        markServerUnavailable(settings);
                        runOfflineOnWorker(id, modeAtCapture, target, room, enrolled, frame, phonePosition, displayRotation, panned, startedAt);
                        return;
                    }
                    main.post(() -> {
                        if (id != generation) return;
                        pendingCall = null;
                        retry(id, "Connection interrupted", "Check the network and server. Trying again.");
                    });
                }
            });
        });
    }

    private void markServerUnavailable(VisionClient.Settings settings) {
        long cooldown = (settings != null && (settings.url().contains("127.0.0.1") || settings.url().contains("localhost")))
                ? 8000L : 20000L;
        serverUnavailableUntil = SystemClock.elapsedRealtime() + cooldown;
    }

    private void runOfflineSample(
            int id,
            SessionMode modeAtCapture,
            String target,
            String room,
            ObservationStore.EnrolledItem enrolled,
            CameraScanner.CapturedFrame frame,
            float[] phonePosition,
            int displayRotation,
            boolean panned,
            long startedAt
    ) {
        networkWorker.execute(() -> runOfflineOnWorker(
                id, modeAtCapture, target, room, enrolled, frame, phonePosition, displayRotation, panned, startedAt));
    }

    private void runOfflineOnWorker(
            int id,
            SessionMode modeAtCapture,
            String target,
            String room,
            ObservationStore.EnrolledItem enrolled,
            CameraScanner.CapturedFrame frame,
            float[] phonePosition,
            int displayRotation,
            boolean panned,
            long startedAt
    ) {
        try {
            if (modeAtCapture == SessionMode.SWEEP) {
                var sweepRes = offlineDetector.sweep(frame.jpeg(), room, enrolledSignatureMap());
                main.post(() -> {
                    if (id != generation) return;
                    pendingCall = null;
                    lastRoundTripMs = SystemClock.elapsedRealtime() - startedAt;
                    if (!activeOfflineFallback) {
                        activeOfflineFallback = true;
                        updateModeBadge();
                    }
                    if (motion.isCurrent(phonePosition) && camera.rotation() == displayRotation) {
                        lastSampleOrientation = phonePosition;
                        applySweepResult(id, sweepRes, frame.width(), frame.height(), true, panned);
                    } else {
                        show("Checking camera position", "Hold the phone steady briefly.", "movement", false);
                        scheduleScan(id, 400);
                    }
                });
            } else {
                float[] sig = enrolled != null ? enrolled.signature() : null;
                String enrolledName = enrolled != null ? enrolled.name() : "";
                boolean supported = offlineDetector.supportsTarget(target, sig != null && sig.length == OfflineVisionLogic.SIGNATURE_LENGTH);
                var obs = offlineDetector.detect(frame.jpeg(), target, sig, enrolledName);
                main.post(() -> {
                    if (id != generation) return;
                    pendingCall = null;
                    lastRoundTripMs = SystemClock.elapsedRealtime() - startedAt;
                    if (!activeOfflineFallback) {
                        activeOfflineFallback = true;
                        updateModeBadge();
                    }
                    if (!supported && !"unclear".equals(obs.status())) {
                        views.clearOverlay();
                        show("Offline vocabulary limit",
                                "“" + target + "” isn’t in the offline detector. Connect to the FindIt server or enroll a photo.",
                                "offline-unsupported", false);
                        scheduleScan(id, 2200);
                        return;
                    }
                    if (motion.isCurrent(phonePosition) && camera.rotation() == displayRotation) {
                        lastSampleOrientation = phonePosition;
                        applyObservation(id, obs, frame.width(), frame.height(), true, panned);
                    } else {
                        show("Checking camera position", "Hold the phone steady briefly.", "movement", false);
                        scheduleScan(id, 400);
                    }
                });
            }
        } catch (IOException error) {
            main.post(() -> {
                if (id != generation) return;
                pendingCall = null;
                retry(id, "Offline detector error", error.getMessage());
            });
        }
    }

    private void applyObservation(
            int id,
            VisionClient.Observation result,
            int frameWidth,
            int frameHeight,
            boolean offlineMode,
            boolean panned
    ) {
        failures = 0;
        String status = result.status();
        boolean centered = false;
        if ("unclear".equals(status)) {
            lastSignal = "";
            views.clearOverlay();
            show("Camera view unclear", "Try better lighting or hold the phone steady.", "unclear", false);
        } else if ("not_found".equals(status)) {
            lastSignal = "";
            consecutiveNotFound++;
            views.clearOverlay();
            show("Still searching for " + activeTarget, "Slowly aim at another part of the area.", "not-found", false);
        } else {
            consecutiveNotFound = 0;
            String direction = Guidance.direction(result.x(), result.y());
            centered = direction.isEmpty();
            String signal = centered ? "center" : direction;
            String body = centered ? "It’s in the center of the camera view."
                    : "Aim your phone slightly " + direction + ".";
            String context = result.context();
            if (!context.isEmpty()) body += " It appears " + context.replaceAll("[.!?]+$", "") + ".";

            float[] box = result.box();
            if (box == null) {
                box = new float[]{
                        (float) Math.max(0, result.x() - 0.08),
                        (float) Math.max(0, result.y() - 0.08),
                        (float) Math.min(1, result.x() + 0.08),
                        (float) Math.min(1, result.y() + 0.08)
                };
            }
            String boxLabel = (result.label() != null && !result.label().isEmpty()) ? result.label() : activeTarget;
            if (!context.isEmpty()) boxLabel += " · " + context;
            views.setOverlay(
                    List.of(new FindItView.OverlayBox(box, boxLabel, true, centered, (float) result.confidence())),
                    frameWidth, frameHeight, showOverlay
            );

            show("Found " + activeTarget, body, "found-" + signal, false);
            if (lastSignal.isEmpty() || (centered && !lastSignal.equals("center"))) vibrate(centered);
            lastSignal = signal;
            long now = SystemClock.elapsedRealtime();
            if (!context.equals(lastContext) || now - lastSavedAt >= 15000) {
                String target = activeTarget;
                lastContext = context;
                lastSavedAt = now;
                storageWorker.execute(() -> {
                    try {
                        sightings.remember(target, context);
                    } catch (SQLiteException error) {
                        main.post(() -> {
                            if (id == generation) show("Could not save last seen", "Object search is still running.",
                                    "storage-error", false);
                        });
                    }
                });
            }
        }

        boolean zoomChanged = maybeAdjustSmartZoom(status, result.x(), result.y(), result.box());
        long nextDelay = Guidance.nextScanDelayMs(
                offlineMode, false, status, centered, consecutiveNotFound, panned, lastRoundTripMs);
        if (zoomChanged) nextDelay = Math.max(nextDelay, 650L);
        scheduleScan(id, nextDelay);
    }

    private void applySweepResult(
            int id,
            VisionClient.SweepResult sweepRes,
            int frameWidth,
            int frameHeight,
            boolean offlineMode,
            boolean panned
    ) {
        failures = 0;
        if ("unclear".equals(sweepRes.status())) {
            views.clearOverlay();
            show("Camera view unclear", "Try better lighting or slowly pan the camera.", "unclear", false);
            scheduleScan(id, Guidance.nextScanDelayMs(offlineMode, true, "unclear", false, 0, panned, lastRoundTripMs));
            return;
        }
        List<VisionClient.SweepItem> items = sweepRes.items();
        if (items.isEmpty()) {
            views.clearOverlay();
            show("Sweeping room", "Pan slowly across tables, desks, and shelves.", "sweep-empty", false);
            scheduleScan(id, Guidance.nextScanDelayMs(offlineMode, true, "not_found", false, 1, panned, lastRoundTripMs));
            return;
        }

        List<FindItView.OverlayBox> boxes = new ArrayList<>();
        List<String> newDescriptions = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            VisionClient.SweepItem item = items.get(i);
            String label = item.context().isEmpty() ? item.label() : item.label() + " · " + item.context();
            boxes.add(new FindItView.OverlayBox(item.box(), label, item.enrolled(), false, (float) item.confidence()));

            String key = ObservationStore.key(item.label());
            sweepFound.put(key, item.label());
            if (sweepAnnounced.add(key)) {
                String desc = item.context().isEmpty() ? item.label() : item.label() + " " + item.context();
                newDescriptions.add(desc);
            }
        }
        views.setOverlay(boxes, frameWidth, frameHeight, showOverlay);

        String room = activeRoom;
        storageWorker.execute(() -> {
            try {
                for (VisionClient.SweepItem item : items) {
                    sightings.remember(item.label(), item.context(), room);
                }
            } catch (SQLiteException ignored) {
                // Keep sweeping even if a row write fails.
            }
        });

        if (!newDescriptions.isEmpty()) {
            vibrate(false);
            String summary = String.join(", ", newDescriptions.subList(0, Math.min(3, newDescriptions.size())));
            show("Spotted " + sweepFound.size() + (sweepFound.size() == 1 ? " item" : " items"),
                    summary + ".", "sweep-new-" + sweepFound.size(), true);
        } else {
            show("Sweeping room (" + sweepFound.size() + " saved)",
                    "Keep panning slowly or tap Stop search when finished.", "sweep-progress", false);
        }
        scheduleScan(id, Guidance.nextScanDelayMs(offlineMode, true, "found", false, 0, panned, lastRoundTripMs));
    }

    private boolean maybeAdjustSmartZoom(String status, double x, double y, float[] box) {
        if (!camera.hasZoom() || "unclear".equals(status)) return false;
        float current = camera.zoomRatio();
        float next = Guidance.nextSmartZoom(
                activeTarget,
                smartZoom,
                manualZoomOverride,
                current,
                camera.maxZoomRatio(),
                "found".equals(status),
                x,
                y,
                box,
                consecutiveNotFound
        );
        if (Math.abs(next - current) >= 0.15f) {
            float applied = camera.setZoomRatio(next);
            views.setZoom(true, applied);
            return true;
        }
        return false;
    }

    private void toggleManualZoom() {
        if (!camera.hasZoom()) return;
        manualZoomOverride = true;
        float current = camera.zoomRatio();
        float targetZoom = current >= 1.45f ? 1.0f : Math.min(camera.maxZoomRatio(), 1.85f);
        float applied = camera.setZoomRatio(targetZoom);
        views.setZoom(true, applied);
        show("Camera zoom", String.format(Locale.US, "Zoom set to %.1f×.", applied), "zoom", true);
    }

    private void applyVoiceZoom(Guidance.Action action) {
        if (sessionMode == SessionMode.IDLE) {
            show("Camera is off", "Start a search before adjusting zoom.", "zoom-idle", true);
            return;
        }
        if (!camera.hasZoom()) {
            show("Zoom unavailable", "This camera does not support zoom.", "zoom-unavailable", true);
            return;
        }
        manualZoomOverride = action != Guidance.Action.ZOOM_RESET;
        float current = camera.zoomRatio();
        float targetZoom = switch (action) {
            case ZOOM_IN -> Math.min(camera.maxZoomRatio(), Math.max(1.85f, current + 0.6f));
            case ZOOM_OUT -> Math.max(1.0f, current - 0.6f);
            default -> 1.0f;
        };
        float applied = camera.setZoomRatio(targetZoom);
        views.setZoom(true, applied);
        show("Zoom " + String.format(Locale.US, "%.1f×", applied),
                action == Guidance.Action.ZOOM_RESET ? "Smart zoom resumed." : "Camera zoom updated.", "zoom-voice", true);
    }

    private void showCameraPanel() {
        views.searching(true, false);
        if (!accessibility.isEnabled() && views.root.isInTouchMode()) views.revealSearch();
    }

    private void retry(int id, String headline, String message) {
        failures = Math.min(failures + 1, 4);
        show(headline, message, "retry-" + headline, false);
        scheduleScan(id, Math.min(18000, 1800L * (1L << failures)));
    }

    private void stopSession() {
        generation++;
        sessionMode = SessionMode.IDLE;
        activeTarget = "";
        activeRoom = "";
        enrollingName = "";
        activeEnrolled = null;
        pendingTarget = "";
        pendingSweepRoom = null;
        pendingEnrollName = "";
        if (pendingScan != null) main.removeCallbacks(pendingScan);
        pendingScan = null;
        if (pendingCall != null) pendingCall.cancel();
        pendingCall = null;
        camera.stop();
        motion.stop();
        endListening();
        speech.stopSpeech();
        failures = 0;
        consecutiveNotFound = 0;
        lastSignal = "";
        lastContext = null;
        lastSampleOrientation = null;
        views.searching(false, false);
        views.enrolling(false);
    }

    private void stopWithFeedback() {
        boolean wasSweep = sessionMode == SessionMode.SWEEP;
        List<String> swept = new ArrayList<>(sweepFound.values());
        sweepFound.clear();
        sweepAnnounced.clear();
        stopSession();
        if (wasSweep) {
            if (swept.isEmpty()) {
                show("Room sweep complete", "No everyday belongings were saved during this sweep.", "sweep-stop", true);
            } else {
                String list = String.join(", ", swept.subList(0, Math.min(6, swept.size())));
                if (swept.size() > 6) list += ", and " + (swept.size() - 6) + " more";
                show("Room sweep complete", "Remembered " + swept.size() + " items: " + list + ".", "sweep-stop", true);
            }
        } else {
            show("Search stopped", "The camera is off.", "stop", true);
        }
    }

    private void activateVoice() {
        if (speech.listening()) {
            boolean wasManual = listeningManually;
            endListening();
            if (wasManual) return;
        }
        if (!speech.available()) {
            show("Voice recognition unavailable", "Use the search field or enable an Android speech service.",
                    "voice-unavailable", true);
        } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            listenAfterGrant = true;
            micPermission.launch(Manifest.permission.RECORD_AUDIO);
        } else {
            listen(true);
        }
    }

    private void checkVoiceWindow() {
        if (!foreground) return;
        long now = SystemClock.elapsedRealtime();
        boolean activeScan = sessionMode == SessionMode.SEARCH || sessionMode == SessionMode.SWEEP;
        if (handsFree && activeScan && now >= nextVoiceAt && !speech.listening()
                && !speech.speaking() && speech.available()
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            listen(false);
        }
        main.postDelayed(voiceTicker, 1000);
    }

    private void listen(boolean manual) {
        listeningManually = manual;
        views.listening(manual ? "Starting microphone…" : "Listening for a follow-up…");
        views.readStatus.setEnabled(false);
        main.removeCallbacks(voiceTimeout);
        main.postDelayed(voiceTimeout, manual ? MANUAL_VOICE_TIMEOUT : 6500);
        speech.listen(new SpeechControls.Listener() {
            @Override
            public void phaseChanged(String phase) {
                if (manual && phase.equals("Listening…")) {
                    views.listening("Listening… " + VOICE_EXAMPLES);
                } else {
                    views.listening(phase);
                }
            }

            @Override
            public void heard(List<String> alternatives) {
                endListening();
                var command = Guidance.voiceCommand(alternatives, manual);
                switch (command.action()) {
                    case STOP -> stopWithFeedback();
                    case START -> startSearch(enteredTarget());
                    case FIND -> startSearch(command.target());
                    case LAST_SEEN -> lastSeen(command.target().isEmpty() ? enteredTarget() : command.target());
                    case SWEEP -> startSweep(command.target());
                    case SAVED_ITEMS -> openSavedItems();
                    case ENROLL -> promptEnroll(command.target());
                    case REPEAT -> repeatGuidance();
                    case HELP -> show("Voice commands", VOICE_EXAMPLES, "voice-help", true);
                    case ZOOM_IN, ZOOM_OUT, ZOOM_RESET -> applyVoiceZoom(command.action());
                    case MODE_OFFLINE -> {
                        detectionMode = MODE_OFFLINE;
                        prefs.edit().putString("detection_mode", detectionMode).apply();
                        activeOfflineFallback = true;
                        updateModeBadge();
                        show("Offline mode", "Using on-device detection.", "mode-offline", true);
                    }
                    case MODE_AUTO -> {
                        detectionMode = MODE_AUTO;
                        serverUnavailableUntil = 0;
                        activeOfflineFallback = false;
                        prefs.edit().putString("detection_mode", detectionMode).apply();
                        updateModeBadge();
                        show("Auto mode", "Using FindIt server with offline fallback.", "mode-auto", true);
                    }
                    case NONE -> {
                        if (manual) show("No command heard", VOICE_EXAMPLES, "no-voice", true);
                    }
                }
            }

            @Override
            public void noResult(int error) {
                endListening();
                if (!manual) {
                    renderFeedback();
                    return;
                }
                String message = switch (error) {
                    case SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Check your connection or enter an item name.";
                    case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, SpeechRecognizer.ERROR_AUDIO ->
                            "Check microphone access in Android settings or enter an item name.";
                    case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                            "Install English in your Android speech settings or enter an item name.";
                    case SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_TOO_MANY_REQUESTS ->
                            "Wait a moment and try Voice command again, or enter an item name.";
                    default -> "Try Voice command again or enter an item name.";
                };
                show("Couldn’t hear a command", message, "no-voice", true);
            }
        });
    }

    private void finishListeningTimeout() {
        boolean manual = listeningManually;
        endListening();
        if (manual) show("Listening timed out", "Try Voice command again or enter an item name.", "voice-timeout", true);
        else renderFeedback();
    }

    private void endListening() {
        main.removeCallbacks(voiceTimeout);
        speech.cancelListening();
        views.listening(null);
        views.readStatus.setEnabled(true);
        listeningManually = false;
        nextVoiceAt = SystemClock.elapsedRealtime() + VOICE_GAP;
    }

    private void lastSeen(String target) {
        if (target.isEmpty()) {
            show("Choose an object", "Enter an object name or say “last seen” and the name.", "empty-memory", true);
            return;
        }
        storageWorker.execute(() -> {
            try {
                var seen = sightings.lastSeen(target);
                main.post(() -> {
                    if (!foreground) return;
                    if (seen == null) {
                        show("No last-seen entry", "There’s no saved sighting for " + target + ".", "memory-empty", true);
                        return;
                    }
                    String time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                            .format(new Date(seen.timestamp()));
                    String context = seen.context().isEmpty() ? "No surroundings were recorded."
                            : "It appeared " + seen.context().replaceAll("[.!?]+$", "") + ".";
                    String roomText = seen.room().isEmpty() ? "" : " Room: " + seen.room() + ".";
                    show("Last seen " + target, time + ". " + context + roomText, "memory", true);
                });
            } catch (SQLiteException error) {
                main.post(() -> {
                    if (foreground) show("Last seen unavailable", "Couldn’t read local storage.", "storage-error", true);
                });
            }
        });
    }

    private void openSavedItems() {
        storageWorker.execute(() -> {
            List<ObservationStore.EnrolledItem> enrolled = sightings.enrolledItems();
            List<ObservationStore.Sighting> recent = sightings.recentSightings(20);
            List<String> presets = sightings.presets(prefs);
            main.post(() -> {
                if (!foreground) return;
                showSavedItemsDialog(enrolled, recent, presets);
            });
        });
    }

    private void showSavedItemsDialog(
            List<ObservationStore.EnrolledItem> enrolled,
            List<ObservationStore.Sighting> recent,
            List<String> presets
    ) {
        Context context = this;
        ScrollView scroll = new ScrollView(context);
        LinearLayout body = FindItView.column(context);
        int pad = FindItView.dp(context, 18);
        body.setPadding(pad, FindItView.dp(context, 8), pad, pad);
        scroll.addView(body);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Saved & enrolled items")
                .setView(scroll)
                .setPositiveButton("Done", null)
                .create();

        TextView enrolledHeading = FindItView.label(context, "Enrolled reference photos", 16, FindItView.TEXT, true);
        FindItView.markHeading(enrolledHeading);
        FindItView.add(body, enrolledHeading, 4);
        if (enrolled.isEmpty()) {
            FindItView.add(body, FindItView.label(context, "No enrolled photos yet. Tap Enroll photo to teach FindIt your personal belongings.", 14, FindItView.MUTED, false), 4);
        } else {
            for (ObservationStore.EnrolledItem item : enrolled) {
                LinearLayout row = FindItView.column(context);
                row.setPadding(pad / 2, pad / 2, pad / 2, pad / 2);
                row.setBackground(FindItView.card(context, FindItView.SURFACE, 12, FindItView.BORDER));

                if (item.imagePath() != null && !item.imagePath().isEmpty() && new File(item.imagePath()).isFile()) {
                    ImageView thumb = new ImageView(context);
                    thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    thumb.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = 4;
                    Bitmap bmp = BitmapFactory.decodeFile(item.imagePath(), opts);
                    if (bmp != null) thumb.setImageBitmap(bmp);
                    var thumbLp = new LinearLayout.LayoutParams(FindItView.dp(context, 48), FindItView.dp(context, 48));
                    row.addView(thumb, thumbLp);
                }

                LinearLayout info = FindItView.column(context);
                FindItView.add(info, FindItView.label(context, item.name(), 15, FindItView.TEXT, true), 0);
                FindItView.add(info, FindItView.label(context, item.synced() ? "Synced with server" : "Local offline reference", 14, FindItView.MUTED, false), 2);
                FindItView.add(row, info, 4);

                Button findBtn = FindItView.compactButton(context, "Find " + item.name());
                findBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    views.target.setText(item.name());
                    startSearch(item.name());
                });
                FindItView.add(row, findBtn, 8);

                Button delBtn = FindItView.compactButton(context, "Delete " + item.name());
                delBtn.setOnClickListener(v -> {
                    deleteEnrolledItem(item);
                    dialog.dismiss();
                });
                FindItView.add(row, delBtn, 6);
                FindItView.add(body, row, 8);
            }
        }

        TextView recentHeading = FindItView.label(context, "Recent sightings", 16, FindItView.TEXT, true);
        FindItView.markHeading(recentHeading);
        FindItView.add(body, recentHeading, 16);
        if (recent.isEmpty()) {
            FindItView.add(body, FindItView.label(context, "No recent sightings saved yet. Search or run Sweep room.", 14, FindItView.MUTED, false), 4);
        } else {
            DateFormat fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
            for (ObservationStore.Sighting sighting : recent) {
                LinearLayout row = FindItView.column(context);
                row.setPadding(pad / 2, pad / 2, pad / 2, pad / 2);
                row.setBackground(FindItView.card(context, FindItView.SURFACE, 12, FindItView.BORDER));

                LinearLayout info = FindItView.column(context);
                String name = sighting.target().isEmpty() ? "Object" :
                        Character.toUpperCase(sighting.target().charAt(0)) + sighting.target().substring(1);
                FindItView.add(info, FindItView.label(context, name, 15, FindItView.TEXT, true), 0);
                StringBuilder sub = new StringBuilder(fmt.format(new Date(sighting.timestamp())));
                if (!sighting.context().isEmpty()) sub.append(" · ").append(sighting.context());
                if (!sighting.room().isEmpty()) sub.append(" · ").append(sighting.room());
                FindItView.add(info, FindItView.label(context, sub.toString(), 13, FindItView.MUTED, false), 2);
                FindItView.add(row, info, 0);

                Button findBtn = FindItView.compactButton(context, "Find " + name);
                findBtn.setOnClickListener(v -> {
                    dialog.dismiss();
                    views.target.setText(sighting.target());
                    startSearch(sighting.target());
                });
                FindItView.add(row, findBtn, 8);
                FindItView.add(body, row, 8);
            }
        }

        TextView presetsHeading = FindItView.label(context, "Quick-pick presets", 16, FindItView.TEXT, true);
        FindItView.markHeading(presetsHeading);
        FindItView.add(body, presetsHeading, 16);
        Button restore = FindItView.button(context, "Restore default presets (" + presets.size() + " saved)", false);
        restore.setOnClickListener(v -> storageWorker.execute(() -> {
            sightings.restoreDefaultPresets(prefs);
            main.post(() -> {
                refreshPresetsAndEnrolled();
                dialog.dismiss();
                show("Presets restored", "Default quick-pick items restored.", "presets-restored", true);
            });
        }));
        FindItView.add(body, restore, 6);

        dialog.show();
    }

    private void deleteEnrolledItem(ObservationStore.EnrolledItem item) {
        storageWorker.execute(() -> {
            sightings.deleteEnrolled(item.id());
            main.post(() -> {
                refreshPresetsAndEnrolled();
                show("Removed enrolled item", item.name() + " deleted.", "enroll-deleted", true);
            });
        });
        VisionClient.Settings settings = null;
        try {
            settings = parseSettingsForCurrentMode();
        } catch (IllegalArgumentException ignored) {
            // No valid server settings.
        }
        if (settings != null && item.synced()) {
            VisionClient.Settings finalSettings = settings;
            networkWorker.execute(() -> {
                try {
                    new VisionClient.Call().deleteEnrolled(finalSettings, item.id());
                } catch (IOException ignored) {
                    // Best-effort remote cleanup.
                }
            });
        }
    }

    private void show(String headline, String message, String key, boolean immediate) {
        title = headline;
        detail = message;
        renderFeedback();
        long now = SystemClock.elapsedRealtime();
        boolean changed = !key.equals(spokenKey) && now - lastSpokenAt >= 1600;
        if (foreground && announceGuidance && speech.canSpeak() && !speech.listening()
                && (immediate || !speech.speaking())
                && (immediate || changed || now - lastSpokenAt >= 9500)) {
            if (speech.speak(headline + ". " + message)) {
                spokenKey = key;
                lastSpokenAt = now;
            }
        }
    }

    private void renderFeedback() {
        views.feedback(title, detail, !announceGuidance || !speech.canSpeak());
        views.readStatus.setVisibility(speech.canSpeak() && !title.equals("Ready to search")
                ? View.VISIBLE : View.GONE);
    }

    private void repeatGuidance() {
        if (speech.listening()) endListening();
        if (speech.speak(title + ". " + detail)) {
            lastSpokenAt = SystemClock.elapsedRealtime();
        } else {
            show("Spoken guidance unavailable", "Enable an English text-to-speech voice in Android settings.",
                    "speech-unavailable", false);
        }
    }

    private void vibrate(boolean center) {
        if (!vibrateGuidance) return;
        Vibrator vibrator = getSystemService(Vibrator.class);
        if (vibrator == null || !vibrator.hasVibrator()) return;
        long[] pattern = center ? new long[]{0, 60, 65, 90} : new long[]{0, 75};
        if (Build.VERSION.SDK_INT >= 26) vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1));
        else vibrator.vibrate(pattern, -1);
    }

    private void openSettings() {
        boolean wasSearching = sessionMode != SessionMode.IDLE;
        stopSession();
        if (wasSearching) show("Search stopped", "The camera is off while Settings is open.", "", false);
        Context context = this;
        var scroll = new ScrollView(context);
        var form = FindItView.column(context);
        int pad = FindItView.dp(context, 22);
        form.setPadding(pad, 0, pad, pad);
        scroll.addView(form);

        TextView accessibilityHeading = FindItView.label(context, "Voice and accessibility", 20, FindItView.TEXT, true);
        FindItView.markHeading(accessibilityHeading);
        FindItView.add(form, accessibilityHeading, 12);
        Switch spoken = settingsSwitch(form, "Spoken guidance", announceGuidance);
        Switch followUps = settingsSwitch(form, "Hands-free follow-ups", handsFree);
        FindItView.add(form, FindItView.label(context,
                "During a search, FindIt listens briefly for follow-up commands. It uses Android’s speech service when on-device recognition is unavailable.",
                14, FindItView.MUTED, false), 4);
        TextView rateLabel = FindItView.label(context, "Guidance speed", 16, FindItView.TEXT, true);
        Spinner rate = new Spinner(context);
        rate.setId(View.generateViewId());
        rateLabel.setLabelFor(rate.getId());
        rate.setMinimumHeight(FindItView.dp(context, 52));
        var rateOptions = new ArrayAdapter<>(context, android.R.layout.simple_spinner_item,
                new String[]{"Slow", "Normal", "Fast"});
        rateOptions.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        rate.setAdapter(rateOptions);
        rate.setSelection(speechSpeed);
        FindItView.add(form, rateLabel, 14);
        FindItView.add(form, rate, 4);
        Button sampleVoice = FindItView.button(context, "Preview guidance voice", false);
        TextView voicePreviewStatus = FindItView.label(context, "", 14, FindItView.MUTED, false);
        voicePreviewStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sampleVoice.setOnClickListener(view -> {
            speech.setSpeechRate(SPEECH_RATES[rate.getSelectedItemPosition()]);
            boolean started = speech.speak("FindIt. Aim your phone slightly to the left.");
            voicePreviewStatus.setText(started ? "" : "Enable an English text-to-speech voice in Android settings.");
        });
        FindItView.add(form, sampleVoice, 8);
        FindItView.add(form, voicePreviewStatus, 4);
        Switch haptics = settingsSwitch(form, "Vibrate on detection", vibrateGuidance);
        Switch overlaySwitch = settingsSwitch(form, "Show boxes around detected items", showOverlay);
        Switch zoomSwitch = settingsSwitch(form, "Smart zoom for small objects", smartZoom);

        TextView connectionHeading = FindItView.label(context, "Detection and connection", 20, FindItView.TEXT, true);
        FindItView.markHeading(connectionHeading);
        FindItView.add(form, connectionHeading, 24);
        TextView modeLabel = FindItView.label(context, "Detection mode", 15, FindItView.TEXT, true);
        FindItView.add(form, modeLabel, 8);
        RadioGroup modeGroup = new RadioGroup(context);
        RadioButton modeAuto = new RadioButton(context);
        modeAuto.setText("Auto (Server when connected, offline fallback)");
        RadioButton modeOffline = new RadioButton(context);
        modeOffline.setText("On-device offline (Works anywhere without PC)");
        RadioButton modeServer = new RadioButton(context);
        modeServer.setText("Server only (YOLOE / OpenAI / Ollama)");
        for (RadioButton option : new RadioButton[]{modeAuto, modeOffline, modeServer}) {
            option.setMinHeight(FindItView.dp(context, 48));
        }
        modeGroup.addView(modeAuto);
        modeGroup.addView(modeOffline);
        modeGroup.addView(modeServer);
        if (MODE_OFFLINE.equals(detectionMode)) modeOffline.setChecked(true);
        else if (MODE_SERVER.equals(detectionMode)) modeServer.setChecked(true);
        else modeAuto.setChecked(true);
        FindItView.add(form, modeGroup, 4);

        EditText address = settingField(form, "Server URL", "http://192.168.1.25:8765",
                prefs.getString("url", DEFAULT_URL), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 600);
        var discover = FindItView.button(context, "Find computer on Wi-Fi", false);
        FindItView.add(form, discover, 8);
        EditText code = settingField(form, "FindIt access code", "Optional over USB",
                prefs.getString("access_code", ""), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 200);

        FindItView.add(form, FindItView.label(context, "Server mode sends snapshots to your vision service. Offline mode processes frames directly on this phone.",
                14, FindItView.MUTED, false), 10);

        var check = FindItView.button(context, "Check connection", false);
        FindItView.add(form, check, 12);
        TextView result = FindItView.label(context, "", 14, FindItView.TEXT, false);
        result.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        FindItView.add(form, result, 4);
        var erase = FindItView.button(context, "Clear last-seen notes", false);
        FindItView.add(form, erase, 10);

        var discovery = new LanDiscovery(context);
        var dialog = new AlertDialog.Builder(this).setTitle("FindIt settings").setView(scroll)
                .setNegativeButton("Cancel", null).setPositiveButton("Save", null).create();
        dialog.setOnDismissListener(d -> {
            discovery.cancel();
            speech.stopSpeech();
            speech.setSpeechRate(SPEECH_RATES[speechSpeed]);
        });
        discover.setOnClickListener(view -> {
            discover.setEnabled(false);
            result.setText("Searching Wi-Fi for FindIt computer…");
            discovery.start(servers -> main.post(() -> {
                if (!dialog.isShowing()) return;
                discover.setEnabled(true);
                if (servers.isEmpty()) {
                    result.setText("No FindIt computer found on Wi-Fi. Run start_wifi.ps1 on your PC, or enter the URL manually.");
                } else if (servers.size() == 1) {
                    var found = servers.get(0);
                    address.setText(found.url());
                    result.setText("Found " + found.name() + " at " + found.url()
                            + ". Enter the access code, then tap Check connection.");
                } else {
                    String[] labels = new String[servers.size()];
                    for (int i = 0; i < servers.size(); i++) {
                        var s = servers.get(i);
                        labels[i] = s.name() + " (" + s.url() + ")";
                    }
                    new AlertDialog.Builder(context)
                            .setTitle("Choose FindIt computer")
                            .setItems(labels, (picker, which) -> {
                                var chosen = servers.get(which);
                                address.setText(chosen.url());
                                result.setText("Selected " + chosen.name() + ". Enter the access code, then tap Check connection.");
                            })
                            .show();
                }
            }));
        });
        check.setOnClickListener(view -> {
            VisionClient.Settings settings = readSettings(address, code, result);
            if (settings == null) return;
            check.setEnabled(false);
            result.setText("Checking connection…");
            networkWorker.execute(() -> {
                String message;
                try {
                    new VisionClient.Call().check(settings);
                    serverUnavailableUntil = 0;
                    message = "Connected. Object detection is ready on the FindIt computer.";
                } catch (VisionClient.Failure error) {
                    message = error.getMessage();
                } catch (IOException error) {
                    message = "Could not reach the server. Check the URL and your connection.";
                }
                String text = message;
                main.post(() -> {
                    if (!dialog.isShowing()) return;
                    check.setEnabled(true);
                    result.setText(text);
                });
            });
        });
        erase.setOnClickListener(view -> new AlertDialog.Builder(this).setTitle("Clear last-seen notes?")
                .setMessage("This deletes all saved sightings on this phone.")
                .setNegativeButton("Cancel", null).setPositiveButton("Clear", (confirmation, button) ->
                        storageWorker.execute(() -> {
                            String message;
                            try {
                                sightings.clear();
                                message = "Last-seen notes cleared.";
                            } catch (SQLiteException error) {
                                message = "Could not clear last-seen notes.";
                            }
                            String text = message;
                            main.post(() -> {
                                if (dialog.isShowing()) result.setText(text);
                            });
                        })).show());
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String nextMode = modeOffline.isChecked() ? MODE_OFFLINE : (modeServer.isChecked() ? MODE_SERVER : MODE_AUTO);
            VisionClient.Settings settings = null;
            if (MODE_OFFLINE.equals(nextMode)) {
                try {
                    settings = VisionClient.Settings.parse(address.getText().toString(), code.getText().toString());
                } catch (IllegalArgumentException ignored) {
                    // Offline mode does not require a valid server URL.
                }
            } else {
                settings = readSettings(address, code, result);
                if (settings == null) return;
            }
            detectionMode = nextMode;
            serverUnavailableUntil = 0;
            activeOfflineFallback = MODE_OFFLINE.equals(detectionMode);
            handsFree = followUps.isChecked();
            vibrateGuidance = haptics.isChecked();
            speechSpeed = rate.getSelectedItemPosition();
            showOverlay = overlaySwitch.isChecked();
            smartZoom = zoomSwitch.isChecked();

            var editor = prefs.edit()
                    .putString("detection_mode", detectionMode)
                    .putBoolean("hands_free", handsFree)
                    .putBoolean("vibrate_guidance", vibrateGuidance)
                    .putInt("speech_speed", speechSpeed)
                    .putBoolean("show_overlay", showOverlay)
                    .putBoolean("smart_zoom", smartZoom);
            if (prefs.contains("spoken") || spoken.isChecked() != announceGuidance) {
                announceGuidance = spoken.isChecked();
                editor.putBoolean("spoken", announceGuidance);
            }
            if (settings != null) {
                editor.putString("url", settings.url()).putString("access_code", settings.code());
            }
            editor.apply();
            updateModeBadge();
            dialog.dismiss();
            renderFeedback();
            if (handsFree && speech.available() && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                listenAfterGrant = false;
                micPermission.launch(Manifest.permission.RECORD_AUDIO);
            }
        });
    }

    private Switch settingsSwitch(LinearLayout form, String text, boolean checked) {
        Switch control = new Switch(this);
        control.setText(text);
        control.setTextSize(16);
        control.setChecked(checked);
        control.setMinHeight(FindItView.dp(this, 52));
        FindItView.add(form, control, 4);
        return control;
    }

    private EditText settingField(LinearLayout form, String name, String hint,
                                  String value, int inputType, int limit) {
        TextView label = FindItView.label(this, name, 15, FindItView.TEXT, true);
        EditText field = new EditText(this);
        field.setId(View.generateViewId());
        label.setLabelFor(field.getId());
        field.setSingleLine(true);
        field.setInputType(inputType);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        field.setHint(hint);
        field.setText(value);
        FindItView.add(form, label, 12);
        FindItView.add(form, field, 2);
        return field;
    }

    private VisionClient.Settings readSettings(EditText address, EditText code, TextView result) {
        try {
            return VisionClient.Settings.parse(address.getText().toString(), code.getText().toString());
        } catch (IllegalArgumentException error) {
            result.setText(error.getMessage());
            return null;
        }
    }
}
