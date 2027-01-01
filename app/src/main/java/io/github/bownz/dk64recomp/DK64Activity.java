package io.github.bownz.dk64recomp;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Build;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Hosts DK64: Recompiled. SDLActivity (compiled from the SDL2 source tree Gradle
 * downloads) loads libSDL2.so and libmain.so and runs SDL_main on its own thread.
 *
 * On top of SDLActivity this adds:
 *  - Asset extraction: the UI files that sit next to the desktop executable are packaged in
 *    the APK and extracted to internal storage, where the native code can open them.
 *  - Storage: where saves, mods and the ROM live, with the permission flow
 *    ({@link StorageAccess}); the native side asks via {@link #getDataDirectory()}.
 *  - A blocking document picker that the native nfd replacement calls over JNI.
 *  - Touch controls ({@link TouchControllerView}) as an overlay when there's no physical
 *    gamepad, and the DK64 bottom screen ({@link BottomScreenView}): health, collectibles and action buttons on a second screen if there is
 *    one ({@link SecondScreenPresentation}).
 *  - Game-friendly window behaviour: immersive fullscreen, screen kept on, drawing into
 *    the display cutout, sustained-performance mode.
 */
public class DK64Activity extends SDLActivity
        implements InputManager.InputDeviceListener, DisplayManager.DisplayListener {
    private static final String TAG = "DK64Recomp";
    private static final String ASSET_ROOT = "game";
    private static final int PICK_REQUEST_CODE = 0x6E6664; // "nfd"

    // Must match RequestMode in android/jni/nfd_android.cpp.
    private static final int MODE_OPEN_FILE = 0;
    private static final int MODE_OPEN_MULTIPLE = 1;

    private StorageAccess storage;

    private TouchControllerView overlay;
    private SecondScreenPresentation presentation;
    private InputManager inputManager;
    private DisplayManager displayManager;
    private boolean started;

    private final Object pickLock = new Object();
    private CountDownLatch pickLatch;
    private String pickResult;

    @Override
    protected String[] getLibraries() {
        return new String[] { "c++_shared", "SDL2", "main" };
    }

    // ------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------

    // Screen Orientation (Settings > Gameplay): locked keeps the game in landscape, either way up
    // (the sensor picks); otherwise SDL follows the device's auto-rotate, portrait too. Kept in
    // preferences too, so it's in force from the start, before the game's settings load.
    private static volatile boolean landscapeLock = false;
    private static final String PREF_LANDSCAPE_LOCK = "landscape_lock";

    /** Called by the game when the Check for Updates option is set ("1" on, "0" off). */
    public String setUpdateCheck(String on) {
        UpdateCheck.setEnabled(this, "1".equals(on));
        return null;
    }

    /** Called by the game when the Screen Orientation option is set ("1" locked, "0" not). */
    public String setLandscapeLock(String on) {
        final boolean lock = "1".equals(on);
        landscapeLock = lock;
        getSharedPreferences("dk64", MODE_PRIVATE).edit().putBoolean(PREF_LANDSCAPE_LOCK, lock).apply();
        runOnUiThread(() -> {
            if (lock) {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            } else {
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_USER);
            }
        });
        return null;
    }

    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        if (landscapeLock) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            return;
        }
        super.setOrientationBis(w, h, resizable, hint);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        landscapeLock = getSharedPreferences("dk64", MODE_PRIVATE).getBoolean(PREF_LANDSCAPE_LOCK, false);
        if (landscapeLock) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        }
        // Must finish before SDL starts the native thread, which happens in super.onCreate
        // and later lifecycle callbacks.
        extractAssetsIfNeeded();
        storage = new StorageAccess(this);
        Diagnostics.rotateLogs(this);
        // Checked before the game starts: after a crash the launcher is always shown, even
        // with Skip Launcher on, so a setting that makes the game crash can be changed.
        final String lastCrash = Diagnostics.takeUnreportedCrash(this);
        crashedLastRun = lastCrash != null;

        super.onCreate(savedInstanceState);
        UpdateCheck.maybeCheck(this);   // a newer release on GitHub (once a day, off in Settings)

        configureWindow();
        offerCrashReport(lastCrash);

        inputManager = (InputManager) getSystemService(Context.INPUT_SERVICE);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);

        // SDLActivity builds its layout (with the game surface) in onCreate. If the native
        // libraries failed to load it shows an error instead and mLayout stays null.
        if (mLayout != null) {
            // No focus outline around the game (the theme turns it off too; this covers views
            // SDL made before it applied, such as the game surface).
            mLayout.setDefaultFocusHighlightEnabled(false);
            for (int i = 0; i < mLayout.getChildCount(); i++) {
                mLayout.getChildAt(i).setDefaultFocusHighlightEnabled(false);
            }
            overlay = new TouchControllerView(this);
            mLayout.addView(overlay, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            addFpsCounter();
            // Walk in First Person's button prompts (bottom right, over the game).
            mLayout.addView(new FirstPersonPromptView(this), new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    // ------------------------------------------------------------------------------
    // FPS counter (Graphics > Show FPS)
    // ------------------------------------------------------------------------------

    private android.widget.TextView fpsView;
    private final android.os.Handler fpsHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private int fpsLastFrames = -1, fpsLastShown = -1;
    private long fpsLastTime;

    private void addFpsCounter() {
        fpsView = new android.widget.TextView(this);
        fpsView.setTextColor(0xFFFFFF60);
        fpsView.setShadowLayer(4f, 0f, 0f, 0xFF000000);
        fpsView.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        fpsView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
        int pad = (int) (8 * getResources().getDisplayMetrics().density);
        fpsView.setPadding(pad * 2, pad, pad, pad);
        fpsView.setVisibility(View.GONE);
        mLayout.addView(fpsView, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        fpsHandler.post(fpsTick);
    }

    private final Runnable fpsTick = new Runnable() {
        @Override
        public void run() {
            int frames = GameState.frameCount();
            int displayed = GameState.displayFrameCount();
            long now = android.os.SystemClock.uptimeMillis();
            if (frames < 0) {
                fpsView.setVisibility(View.GONE);
                fpsLastFrames = -1;
                fpsLastShown = -1;
            } else if ((TouchInput.uiState() & 1) != 0) {
                // A menu (menu bar, settings, launcher) is open: the counter sits above the
                // game's own drawing, so it would cover the menu. Hidden until it closes.
                fpsView.setVisibility(View.GONE);
                fpsLastFrames = frames;
                fpsLastShown = displayed;
                fpsLastTime = now;
            } else {
                if (fpsLastFrames >= 0 && now > fpsLastTime && frames >= fpsLastFrames) {
                    float fps = (frames - fpsLastFrames) * 1000f / (now - fpsLastTime);
                    // Frames on screen (what the Framerate setting changes); the game's own
                    // rate if that isn't known.
                    float screenFps = (displayed >= 0 && fpsLastShown >= 0 && displayed >= fpsLastShown)
                        ? (displayed - fpsLastShown) * 1000f / (now - fpsLastTime) : -1f;
                    int shown = GameState.overlay();
                    String fpsText = String.format(java.util.Locale.US, "%.0f FPS", screenFps >= 0 ? screenFps : fps);
                    String areaText = "area " + GameState.areaLabel();
                    fpsView.setText((shown & 3) == 3 ? fpsText + "  \u00B7  " + areaText : (shown & 2) != 0 ? areaText : fpsText);
                    fpsView.setVisibility(View.VISIBLE);
                    fpsView.bringToFront();
                }
                fpsLastFrames = frames;
                fpsLastShown = displayed;
                fpsLastTime = now;
            }
            fpsHandler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        updateTouchControls();
    }

    @Override
    protected void onResume() {
        super.onResume();
        storage.onResume();
        inputManager.registerInputDeviceListener(this, null);
        displayManager.registerDisplayListener(this, null);
        setForeground(true);
        thermalHandler.removeCallbacks(thermalTick);
        thermalHandler.post(thermalTick);
        hideSystemBars();
        preferSixtyHz();
        // Controllers or displays may have changed while we were away.
        updateTouchControls();
        Diagnostics.markPlaying(this);
    }

    @Override
    protected void onPause() {
        // Nothing may stay held while the game can't see the player's fingers.
        if (overlay != null) {
            overlay.releaseAll();
        }
        // Moves from the touch buttons (on either screen) stop, and Z is let go.
        TouchMoves.get().cancel();
        thermalHandler.removeCallbacks(thermalTick);
        if (presentation != null && presentation.getBottomScreen() != null) {
            presentation.getBottomScreen().cancel();
        }
        inputManager.unregisterInputDeviceListener(this);
        displayManager.unregisterDisplayListener(this);
        Diagnostics.markLeaving(this);
        super.onPause();
        setForeground(false);
    }

    @Override
    protected void onStop() {
        // A Presentation is a window of this activity: it must go when the activity stops.
        started = false;
        dismissPresentation();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        Diagnostics.markLeaving(this);
        dismissPresentation();
        TouchInput.shutdown();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            // System bars come back after dialogs, the notification shade, etc.
            hideSystemBars();
            preferSixtyHz();
            // By now the game has usually started SDL: create the shared virtual gamepad if
            // the overlay or action pad wanted it before SDL was ready.
            TouchInput.ensure();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (!storage.onRequestPermissionsResult(requestCode)) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        }
    }

    private void configureWindow() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Use the whole panel, including the area beside a notch or camera cutout.
        WindowManager.LayoutParams attributes = window.getAttributes();
        attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        window.setAttributes(attributes);

        // Sustained performance mode is left off: where it's supported it holds the CPU and GPU
        // to clocks the device can keep up indefinitely without a fan, well below what a
        // cooled handheld like the Thor can run, and busy scenes then miss 30 FPS.
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        android.util.Log.i("DK64Recomp", "Sustained performance mode supported: "
            + (power != null && power.isSustainedPerformanceModeSupported()) + " (not used)");
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        }
    }

    // ------------------------------------------------------------------------------
    // Storage (called from android/jni/android_main.cpp before the game starts)
    // ------------------------------------------------------------------------------

    /**
     * Where saves, config, mods and the imported ROM go. On first launch this asks the
     * player (and requests the storage permission if needed), blocking the native thread
     * until they answer. That happens before the game creates its window.
     */
    @SuppressWarnings("unused")
    /**
     * Called from the native side (android/jni/gpu_driver.cpp) as the renderer starts: the
     * custom Vulkan driver to load, or null for the system driver. Chosen from the app icon's
     * "Graphics driver" shortcut (GpuDriverActivity).
     */
    public String getGpuDriver() {
        String driver = GpuDrivers.forRenderer(this);
        if (GpuDrivers.takeRevertedNotice(this)) {
            runOnUiThread(() -> android.widget.Toast.makeText(this,
                "The custom graphics driver didn't start last time, so the system driver is being used.",
                android.widget.Toast.LENGTH_LONG).show());
        }
        if (driver != null) {
            // Still running after a while: the driver works, keep it.
            new android.os.Handler(getMainLooper()).postDelayed(() -> GpuDrivers.confirmWorking(this), GpuDrivers.TRIAL_MS);
        }
        return driver;
    }

    /** For the in-game Graphics settings: the selected driver id, then "id\tlabel" lines. */
    public String getGpuDriverList() {
        GpuDrivers.Driver selected = GpuDrivers.selected(this);
        StringBuilder sb = new StringBuilder(selected == null ? "" : selected.id);
        for (GpuDrivers.Driver d : GpuDrivers.installed(this)) {
            sb.append('\n').append(d.id).append('\t').append(d.label().replace('\t', ' ').replace('\n', ' '));
        }
        return sb.toString();
    }

    /** From the in-game Graphics settings: use this driver ("" = system) from the next start. */
    public String selectGpuDriver(String id) {
        GpuDrivers.Driver pick = null;
        for (GpuDrivers.Driver d : GpuDrivers.installed(this)) {
            if (d.id.equals(id)) {
                pick = d;
            }
        }
        GpuDrivers.select(this, pick);
        return null;
    }

    /** From the in-game Graphics settings: install or remove driver packages. */
    private static native void nativeSetForeground(boolean foreground);

    private static native void nativeRecordLine(String line);

    /**
     * Every 5 seconds while playing: the phone's temperature and thermal state, into the log and
     * the slowdown recorder, so a slowdown report shows whether the phone was throttling.
     */
    private final android.os.Handler thermalHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable thermalTick = new Runnable() {
        @Override
        public void run() {
            String line = thermalLine();
            if (line != null) {
                Log.i("DK64Recomp", line);
                try { nativeRecordLine(line); } catch (UnsatisfiedLinkError ignored) { }
            }
            thermalHandler.postDelayed(this, 5000);
        }
    };

    private static final String[] THERMAL_NAMES = {
        "none", "light", "moderate", "severe", "critical", "emergency", "shutdown" };

    private String thermalLine() {
        StringBuilder b = new StringBuilder("Phone heat:");
        try {
            Intent battery = registerReceiver(null, new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                int tenths = battery.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (tenths != Integer.MIN_VALUE) {
                    b.append(String.format(java.util.Locale.US, " battery %.1f C", tenths / 10f));
                }
                int plugged = battery.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0);
                b.append(plugged != 0 ? " (charging)" : "");
            }
        } catch (RuntimeException ignored) { }
        if (Build.VERSION.SDK_INT >= 29) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                int status = pm.getCurrentThermalStatus();
                b.append(" | thermal ").append(status >= 0 && status < THERMAL_NAMES.length ? THERMAL_NAMES[status] : String.valueOf(status));
                if (Build.VERSION.SDK_INT >= 30) {
                    // 1.0 = the point where the phone starts throttling hard.
                    float headroom = pm.getThermalHeadroom(0);
                    if (!Float.isNaN(headroom)) {
                        b.append(String.format(java.util.Locale.US, ", headroom %.2f", headroom));
                    }
                }
            }
        }
        return b.length() > "Phone heat:".length() ? b.toString() : null;
    }

    /** Tells the audio watchdog whether the app is in front (sound pauses in the background). */
    private static void setForeground(boolean foreground) {
        try { nativeSetForeground(foreground); } catch (UnsatisfiedLinkError ignored) { }
    }

    /** From native code (Settings > Gameplay > Game Files Location): offers to move the files. */
    /**
     * Haptic Feedback (Input) with the touch controls: a short buzz of the phone's vibrator.
     * From native code (gpu_driver.cpp, phone_haptic_pulse) as "ms,amplitude" (amplitude 1-255).
     */
    public String hapticPulse(String spec) {
        try {
            String[] parts = spec.split(",");
            long ms = Math.max(5, Math.min(300, Long.parseLong(parts[0].trim())));
            int amplitude = Math.max(1, Math.min(255, Integer.parseInt(parts[1].trim())));
            android.os.Vibrator vibrator = (android.os.Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= 26) {
                    vibrator.vibrate(android.os.VibrationEffect.createOneShot(ms,
                        vibrator.hasAmplitudeControl() ? amplitude : android.os.VibrationEffect.DEFAULT_AMPLITUDE));
                } else {
                    vibrator.vibrate(ms);
                }
            }
        } catch (RuntimeException ignored) {
        }
        return "";
    }

    public String changeStorageLocation() {
        runOnUiThread(storage::startChange);
        return null;
    }

    /** From native code: where the game's files are now, for that button's description. */
    public String getStorageDescription() {
        return storage.describeLocation();
    }

    public String openGpuDriverManager() {
        runOnUiThread(() -> startActivity(new Intent(this, GpuDriverActivity.class)
            .putExtra(GpuDriverActivity.EXTRA_DRIVERS, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        return null;
    }

    /** If the game crashed or froze last time, offer to share the log. */
    private static volatile boolean crashedLastRun;

    /** From native code: "1" if the game crashed or froze last time (skip launcher is ignored). */
    public String lastRunCrashed() {
        return crashedLastRun ? "1" : "0";
    }

    private void offerCrashReport(final String crash) {
        if (crash == null) {
            return;
        }
        new android.app.AlertDialog.Builder(this)
            .setTitle("DK64 closed unexpectedly")
            .setMessage("Last time the game had a " + crash + ".\n\nShare the log so it can be fixed? "
                + "It contains the game's technical output and your device model, nothing personal.")
            .setPositiveButton("Share log", (dialog, which) -> Diagnostics.share(this, crash))
            .setNegativeButton("Not now", null)
            .show();
    }

    /** From the in-game settings (Technical > Share Log). */
    public String shareLog() {
        runOnUiThread(() -> Diagnostics.share(this, null));
        return null;
    }

    /** For the in-game settings: e.g. "0.2.0-beta (76e2c32)". */
    /** Called from native code when the game is shutting down (it was quit from its menu). */
    @SuppressWarnings("unused")
    public String gameClosing() {
        Diagnostics.markLeaving(this);
        return null;
    }

    public String getAppVersion() {
        return Diagnostics.version(this);
    }

    /** Rotation (Surface.ROTATION_*) of the game's screen, for the device gyro. */
    @SuppressWarnings({"unused", "deprecation"})
    public String getDisplayRotation() {
        try {
            return Integer.toString(getWindowManager().getDefaultDisplay().getRotation());
        } catch (Exception e) {
            return "0";
        }
    }

    /**
     * RomIcons.assets is a necessary new addition to support Krusha's icons
     * (w/ the Krusha Expansion mod). Maybe I could have exported it from the nrm
     * dynamically, but I'm not smart enough for that.
     */
    public String getDataDirectory() {
        String dir = storage.resolveDataDirectory();
        RomIcons.assets = getAssets();
        RomIcons.dataDirectory = dir;
        BundledMods.install(this, dir);
        return dir;
    }

    // ------------------------------------------------------------------------------
    // Touch controls: overlay, second screen, or none
    // ------------------------------------------------------------------------------

    /**
     * Main screen: the touch controller overlay, only when there's no physical gamepad
     * (a handheld's built-in controls count as one).
     * Second display, if any (e.g. the AYN Thor's lower screen): DK64 action buttons, always,
     * since they add one-tap Z+C moves on top of whatever controls are in use.
     */
    private void updateTouchControls() {
        if (overlay == null) {
            return;
        }

        int touchMode = touchControlsPref();
        overlay.setActive(touchMode == 1 || (touchMode == 0 && !hasPhysicalGamepad()));

        Display second = started && bottomScreenEnabled() ? findSecondDisplay() : null;
        if (second == null || (presentation != null && presentation.getDisplay().getDisplayId() != second.getDisplayId())) {
            dismissPresentation();
        }
        if (second != null && presentation == null) {
            showPresentation(second);
        }
    }

    // Settings > Dual Screen > Bottom Screen (src/game/config.cpp). Kept here too so the choice
    // applies from the start, before the game has loaded its settings.
    private static final String PREFS_DUAL_SCREEN = "dual_screen";

    private boolean bottomScreenEnabled() {
        return getSharedPreferences(PREFS_DUAL_SCREEN, MODE_PRIVATE).getBoolean("bottom_screen", true);
    }

    /** Called from the game's settings (any thread). "1" on, "0" off. */
    @SuppressWarnings("unused")
    public String setBottomScreen(String on) {
        boolean enabled = "1".equals(on);
        getSharedPreferences(PREFS_DUAL_SCREEN, MODE_PRIVATE).edit().putBoolean("bottom_screen", enabled).apply();
        runOnUiThread(this::updateTouchControls);
        return null;
    }

    // Settings > Controls > Touch Controls: 0 auto (only without a controller), 1 on, 2 off.
    private int touchControlsPref() {
        return getSharedPreferences(PREFS_DUAL_SCREEN, MODE_PRIVATE).getInt("touch_controls", 0);
    }

    /** Called from the game's Controls page (any thread): "" reads the mode, "0"-"2" sets it. */
    @SuppressWarnings("unused")
    /** From native code: a menu sound ("0" move, "1" select, "2" back). */
    public String playUiSound(String kind) {
        UiSounds.init(getApplicationContext());
        if (kind != null && !kind.isEmpty()) {
            UiSounds.play(kind.charAt(0) - '0');
        }
        return null;
    }

    public String touchControlsMode(String mode) {
        if (mode != null && !mode.isEmpty()) {
            int value = Math.max(0, Math.min(2, mode.charAt(0) - '0'));
            getSharedPreferences(PREFS_DUAL_SCREEN, MODE_PRIVATE).edit().putInt("touch_controls", value).apply();
            runOnUiThread(this::updateTouchControls);
            return String.valueOf(value);
        }
        return String.valueOf(touchControlsPref());
    }

    /** From native code (Input > Touch > Edit Touch Layout): opens the touch layout editor. */
    @SuppressWarnings("unused")
    public String editTouchLayout() {
        runOnUiThread(() -> {
            if (overlay != null) {
                overlay.bringToFront();
                overlay.startEditing();
            }
        });
        return null;
    }

    private boolean hasPhysicalGamepad() {
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice device = InputDevice.getDevice(id);
            if (device == null || device.isVirtual()) {
                continue;
            }
            int sources = device.getSources();
            if ((sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                return true;
            }
        }
        return false;
    }

    /** From native code: "1" if the device has a second screen (for the bottom screen). */
    public String hasSecondScreen() {
        try {
            DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display ours = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ? getDisplay() : getDefaultDisplayLegacy();
            for (Display display : dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
                if (ours == null || (display.getDisplayId() != ours.getDisplayId() && display.isValid())) {
                    return "1";
                }
            }
        } catch (RuntimeException e) {
            return "1";   // can't tell: keep the options
        }
        return "0";
    }

    /** A display other than ours that can host a presentation, if any. */
    private Display findSecondDisplay() {
        Display ours = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            ? getDisplay() : getDefaultDisplayLegacy();
        for (Display display : displayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (display.getDisplayId() != ours.getDisplayId() && display.isValid()) {
                return display;
            }
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private Display getDefaultDisplayLegacy() {
        return getWindowManager().getDefaultDisplay();
    }

    private void showPresentation(Display display) {
        try {
            presentation = new SecondScreenPresentation(this, display);
            presentation.setOnDismissListener(d -> {
                if (presentation == d) {
                    presentation = null;
                }
            });
            presentation.show();
            Log.i(TAG, "Action buttons on display " + display.getDisplayId() + " (" + display.getName() + ")");
        } catch (WindowManager.InvalidDisplayException e) {
            Log.w(TAG, "Second display went away", e);
            presentation = null;
        }
    }

    private void dismissPresentation() {
        if (presentation != null) {
            SecondScreenPresentation old = presentation;
            presentation = null;
            old.dismiss();
        }
    }

    @Override public void onInputDeviceAdded(int deviceId) { updateTouchControls(); }
    @Override public void onInputDeviceRemoved(int deviceId) { updateTouchControls(); }
    @Override public void onInputDeviceChanged(int deviceId) { updateTouchControls(); }
    @Override public void onDisplayAdded(int displayId) { updateTouchControls(); }
    @Override public void onDisplayRemoved(int displayId) { updateTouchControls(); }
    @Override public void onDisplayChanged(int displayId) {
        // Folding or unfolding moves the window to a different screen with its own modes.
        Display d = getWindow().getDecorView().getDisplay();
        if (d != null && d.getDisplayId() == displayId) {
            preferSixtyHz();
        }
    }

    /**
     * Asks for a steady 60 Hz while the game runs. Screens with adaptive refresh (e.g. a
     * Galaxy Z Fold, 1-120 Hz) otherwise keep changing their rate, and 30 or 60 FPS lands on
     * the refreshes unevenly, so the frame rate looks all over the place even when the game
     * keeps up. 60 Hz divides evenly by both of the game's rates. Screens that only do one
     * rate are left alone.
     */
    private int preferredModeId = -1;

    private void preferSixtyHz() {
        Display display = getWindow().getDecorView().getDisplay();
        if (display == null) {
            display = getWindowManager().getDefaultDisplay();
        }
        if (display == null) {
            return;
        }
        Display.Mode current = display.getMode();
        Display.Mode best = null;
        for (Display.Mode m : display.getSupportedModes()) {
            if (m.getPhysicalWidth() != current.getPhysicalWidth() || m.getPhysicalHeight() != current.getPhysicalHeight()) {
                continue;   // only change the refresh rate, never the resolution
            }
            float rate = m.getRefreshRate();
            if (rate < 59f || rate > 61f) {
                continue;
            }
            best = m;
        }
        if (best == null) {
            return;
        }
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        if (lp.preferredDisplayModeId == best.getModeId() && preferredModeId == best.getModeId()) {
            return;
        }
        lp.preferredDisplayModeId = best.getModeId();
        lp.preferredRefreshRate = best.getRefreshRate();
        getWindow().setAttributes(lp);
        preferredModeId = best.getModeId();
        Log.i(TAG, "Display: asked for " + best.getRefreshRate() + " Hz (mode " + best.getModeId() + ", "
            + best.getPhysicalWidth() + "x" + best.getPhysicalHeight() + "; was " + current.getRefreshRate() + " Hz)");
    }

    // ------------------------------------------------------------------------------
    // Asset extraction
    // ------------------------------------------------------------------------------

    private void extractAssetsIfNeeded() {
        File target = new File(getFilesDir(), ASSET_ROOT);
        File marker = new File(target, ".extracted-version");
        String version = currentVersionTag();

        if (marker.isFile() && version.equals(readSmallFile(marker))) {
            return;
        }

        Log.i(TAG, "Extracting game assets to " + target);
        deleteRecursively(target);
        try {
            copyAssetTree(getAssets(), ASSET_ROOT, target);
            writeSmallFile(marker, version);
        } catch (IOException e) {
            Log.e(TAG, "Asset extraction failed", e);
        }
    }

    private String currentVersionTag() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            // lastUpdateTime changes on every install, so a reinstalled debug build with the
            // same versionCode still refreshes its assets.
            return info.versionName + "/" + info.lastUpdateTime;
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static void copyAssetTree(AssetManager assets, String assetPath, File destination) throws IOException {
        String[] children = assets.list(assetPath);
        if (children == null || children.length == 0) {
            // A file (AssetManager.list returns an empty array for files).
            File parent = destination.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new IOException("Could not create " + parent);
            }
            try (InputStream in = assets.open(assetPath); OutputStream out = new FileOutputStream(destination)) {
                copyStream(in, out);
            }
            return;
        }
        if (!destination.isDirectory() && !destination.mkdirs()) {
            throw new IOException("Could not create " + destination);
        }
        for (String child : children) {
            copyAssetTree(assets, assetPath + "/" + child, new File(destination, child));
        }
    }

    // ------------------------------------------------------------------------------
    // File picker used by android/jni/nfd_android.cpp
    // ------------------------------------------------------------------------------

    /**
     * Called from a native (non-UI) thread. Shows the system picker, waits for the user,
     * and returns real paths for the chosen documents, separated by '\n', or null if the
     * user cancelled. Documents the app can read directly (shared-folder mode) are used in
     * place; anything else is copied into app storage first.
     */
    @SuppressWarnings("unused")
    public String nfdRequest(int mode) {
        synchronized (pickLock) {
            pickResult = null;
            pickLatch = new CountDownLatch(1);

            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                // N64 ROMs and .nrm mods have no registered MIME type.
                intent.setType("*/*");
                if (mode == MODE_OPEN_MULTIPLE) {
                    intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                }
                try {
                    startActivityForResult(intent, PICK_REQUEST_CODE);
                } catch (Exception e) {
                    Log.e(TAG, "No document picker available", e);
                    pickLatch.countDown();
                }
            });

            startPickWatchdog(pickLatch);
            try {
                pickLatch.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            return pickResult;
        }
    }

    /**
     * Called from native code (RecompFrontend's launcher) once a ROM has been supplied: the
     * first game started in that same run crashes, a fresh start never does, so start over.
     * The launcher comes back with Start Game ready.
     */
    @SuppressWarnings("unused")
    public void restartAfterRomImport() {
        Log.i(TAG, "ROM supplied: restarting the app for a clean first start");
        Diagnostics.markLeaving(this);
        runOnUiThread(() -> {
            // Say what's happening, give it a moment to be read, then restart.
            android.widget.Toast.makeText(this, R.string.rom_restart, android.widget.Toast.LENGTH_LONG).show();
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                startActivity(new Intent(this, RestartActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                overridePendingTransition(0, 0);
            }, 1800);
        });
    }

    private static final String PREFS_LAUNCH = "launch";
    private static final String KEY_SHOW_LAUNCHER_ONCE = "show_launcher_once";

    /**
     * From native code (Gameplay > Return to Main Menu): restarts the app and shows the
     * launcher once, even with Skip Launcher on. The game can't go back to the launcher while
     * it runs, so the app starts over.
     */
    @SuppressWarnings("unused")
    public String restartToLauncher() {
        Log.i(TAG, "Returning to the main menu: restarting the app");
        getSharedPreferences(PREFS_LAUNCH, MODE_PRIVATE).edit().putBoolean(KEY_SHOW_LAUNCHER_ONCE, true).commit();
        Diagnostics.markLeaving(this);
        runOnUiThread(() -> new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            // The short wait lets a save the game just made reach the file.
            startActivity(new Intent(this, RestartActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            overridePendingTransition(0, 0);
        }, 400));
        return null;
    }

    /** From native code at startup: "1" once after restartToLauncher (then cleared). */
    @SuppressWarnings("unused")
    public String takeShowLauncherOnce() {
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS_LAUNCH, MODE_PRIVATE);
        boolean once = prefs.getBoolean(KEY_SHOW_LAUNCHER_ONCE, false);
        if (once) {
            prefs.edit().remove(KEY_SHOW_LAUNCHER_ONCE).apply();
        }
        return once ? "1" : "0";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (storage != null && storage.onActivityResult(requestCode, resultCode, data)) {
            return;   // the data folder picker (first launch)
        }
        if (requestCode != PICK_REQUEST_CODE) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }

        Diagnostics.note(this, "File picker: result " + resultCode + (data == null ? " (no data)" : ""));
        if (resultCode != RESULT_OK || data == null) {
            finishPick(null);
            return;
        }

        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                uris.add(clip.getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }

        // Copy off the UI thread: a ROM is tens of megabytes.
        new Thread(() -> {
            StringBuilder paths = new StringBuilder();
            for (Uri uri : uris) {
                try {
                    Diagnostics.note(this, "File picker: reading " + uri);
                    File file = storage != null ? storage.directFileFor(uri) : null;
                    if (file == null) {
                        file = importDocument(uri);
                    }
                    Diagnostics.note(this, "File picker: using " + file + " (" + file.length() + " bytes)");
                    if (paths.length() > 0) {
                        paths.append('\n');
                    }
                    paths.append(file.getAbsolutePath());
                } catch (IOException | RuntimeException e) {
                    Log.e(TAG, "Could not import " + uri, e);
                    Diagnostics.note(this, "File picker: could not import " + uri + ": " + e);
                }
            }
            finishPick(paths.length() > 0 ? paths.toString() : null);
        }, "dk64-import").start();
    }

    /**
     * While the file picker is open: every 5 s (for a minute), checks the UI thread still runs
     * what's posted to it, and if not, writes where every thread is to the session log. (A
     * first ROM import could hang on a black screen, with the picker's result never arriving.)
     */
    private void startPickWatchdog(final CountDownLatch latch) {
        new Thread(() -> {
            final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            for (int i = 0; i < 12 && latch.getCount() > 0; i++) {
                final CountDownLatch beat = new CountDownLatch(1);
                main.post(beat::countDown);
                boolean ok;
                try {
                    ok = beat.await(3, java.util.concurrent.TimeUnit.SECONDS);
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                if (latch.getCount() == 0) {
                    return;
                }
                Diagnostics.note(this, "File picker: still waiting (" + ((i + 1) * 5) + " s), UI thread " + (ok ? "responding" : "NOT responding"));
                if (!ok || i == 2) {
                    StringBuilder sb = new StringBuilder("File picker: threads\n");
                    for (java.util.Map.Entry<Thread, StackTraceElement[]> e : Thread.getAllStackTraces().entrySet()) {
                        sb.append("  ").append(e.getKey().getName()).append(" (").append(e.getKey().getState()).append(")\n");
                        StackTraceElement[] st = e.getValue();
                        for (int k = 0; k < Math.min(st.length, 14); k++) {
                            sb.append("      at ").append(st[k]).append('\n');
                        }
                    }
                    Diagnostics.note(this, sb.toString());
                    if (!ok) {
                        return;
                    }
                }
            }
        }, "dk64-pick-watchdog").start();
    }

    private void finishPick(String result) {
        pickResult = result;
        if (pickLatch != null) {
            pickLatch.countDown();
        }
    }

    /** Copies a picked document into <app external files>/imports, keeping its display name. */
    private File importDocument(Uri uri) throws IOException {
        File base = getExternalFilesDir(null);
        if (base == null) {
            base = getFilesDir();
        }
        File importDir = new File(base, "imports");
        if (!importDir.isDirectory() && !importDir.mkdirs()) {
            throw new IOException("Could not create " + importDir);
        }

        File destination = new File(importDir, sanitize(displayName(uri)));
        try (InputStream in = getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(destination)) {
            if (in == null) {
                throw new IOException("Provider returned no stream");
            }
            copyStream(in, out);
        }
        return destination;
    }

    private String displayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) {
                    return name;
                }
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "imported_file";
    }

    private static String sanitize(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    // ------------------------------------------------------------------------------
    // Small IO helpers
    // ------------------------------------------------------------------------------

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }

    private static String readSmallFile(File file) {
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] bytes = new byte[(int) Math.min(file.length(), 4096)];
            int read = in.read(bytes);
            return read > 0 ? new String(bytes, 0, read, "UTF-8") : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeSmallFile(File file, String contents) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(contents.getBytes("UTF-8"));
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
