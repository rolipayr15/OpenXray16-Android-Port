package org.openxray.android;

import android.content.Context;
import android.util.DisplayMetrics;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.TextView;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;

import java.io.File;
import android.util.Log;

public final class OpenXRayActivity extends SDLActivity {
    public static final String EXTRA_GAME_DATA_URI = "org.openxray.android.GAME_DATA_URI";
    public static final String EXTRA_PROFILE_ID = "org.openxray.android.PROFILE_ID";
    public static final String EXTRA_PROFILE_NAME = "org.openxray.android.PROFILE_NAME";
    public static final String EXTRA_ENGINE_ARGUMENTS = "org.openxray.android.ENGINE_ARGUMENTS";
    public static final String EXTRA_RENDER_SCALE = "org.openxray.android.RENDER_SCALE";
    public static final String EXTRA_VIEW_DISTANCE = "org.openxray.android.VIEW_DISTANCE";
    public static final String EXTRA_MASTER_SERVER_HOST = "org.openxray.android.MASTER_SERVER_HOST";
    public static final String EXTRA_MASTER_SERVER_PORT = "org.openxray.android.MASTER_SERVER_PORT";

    private final GameDiagnostics diagnostics = new GameDiagnostics();

    private GameSource source;
    public static final String EXTRA_RENDERER = "org.openxray.android.RENDERER";
    private String renderer = "vulkan";
    private final java.util.concurrent.ExecutorService voices =
        java.util.concurrent.Executors.newFixedThreadPool(3);
    private View startup;
    private TextView textureStatus;

    public void textureProgress(int done, int total) {
        runOnUiThread(() -> {
            if (mLayout == null || isFinishing() || isDestroyed()) return;
            if (total == 0) {
                if (textureStatus != null) textureStatus.setVisibility(View.GONE);
                return;
            }
            if (textureStatus == null) {
                textureStatus = new TextView(this);
                textureStatus.setTextColor(0xffe0ead8);
                textureStatus.setBackgroundColor(0xcc101610);
                textureStatus.setPadding(24, 12, 24, 12);
                android.widget.RelativeLayout.LayoutParams params = new android.widget.RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                params.addRule(android.widget.RelativeLayout.CENTER_HORIZONTAL);
                params.addRule(android.widget.RelativeLayout.ALIGN_PARENT_BOTTOM);
                params.bottomMargin = 48;
                mLayout.addView(textureStatus, params);
            }
            textureStatus.setText(total < 0 ? getString(R.string.world_object_progress, done) :
                getString(R.string.texture_upload_progress, done, total));
            textureStatus.setVisibility(View.VISIBLE);
        });
    }
    private long started;

    // Called via JNI on the first successful present.
    public void firstFrameReady() {
        runOnUiThread(() -> {
            if (startup == null) return;
            Log.i("OpenXRay", "First " + renderer + " frame after " + (SystemClock.elapsedRealtime() - started) + " ms");
            startup.setVisibility(View.GONE);
            startup = null;
        });
    }

    @Override
    protected void onDestroy() {
        voices.shutdownNow();
        source.scanCancellation.cancel();
        try {
            super.onDestroy();
        } finally {
            File result = new File(appFilesPath, "engine-exit");
            if (result.isFile()) {
                try {
                    String code = new String(java.nio.file.Files.readAllBytes(result.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
                    diagnostics.record("engineExit=" + code);
                    if (!"0".equals(code))
                        android.widget.Toast.makeText(this, "Движок завершился с кодом " + code +
                            ". Сохраните журнал запусков.", android.widget.Toast.LENGTH_LONG).show();
                } catch (java.io.IOException e) {
                    Log.w("OpenXRay", "Cannot read engine status", e);
                }
            }
            diagnostics.stop();
            // SDL and xrEngine keep process-global renderer and plugin state.
            // Only retire the dedicated game process after SDL has joined.
            if (android.os.Build.VERSION.SDK_INT >= 28 && isFinishing() && !isChangingConfigurations() &&
                    (getPackageName() + ":engine").equals(android.app.Application.getProcessName()))
                System.exit(0);
        }
    }

    private String gameDataUri = "";
    private String profileId = "default";
    private String profileName = "Default";
    private String engineArguments = "";
    private String appFilesPath = "";
    private int renderScale = 100;
    private int viewDistance = 100;
    private String masterServerHost = "";
    private int masterServerPort = 28910;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        String selectedUri = getIntent().getStringExtra(EXTRA_GAME_DATA_URI);
        if (selectedUri != null) {
            gameDataUri = selectedUri;
        }
        String selectedProfile = getIntent().getStringExtra(EXTRA_PROFILE_ID);
        if (selectedProfile != null && selectedProfile.matches("[A-Za-z0-9_-]+"))
            profileId = selectedProfile;
        String selectedName = getIntent().getStringExtra(EXTRA_PROFILE_NAME);
        if (selectedName != null)
            profileName = selectedName;
        String selectedArguments = getIntent().getStringExtra(EXTRA_ENGINE_ARGUMENTS);
        if (selectedArguments != null)
            engineArguments = selectedArguments;
        renderScale = Math.max(50, Math.min(100, getIntent().getIntExtra(EXTRA_RENDER_SCALE, 100)));
        viewDistance = Math.max(40, Math.min(100,
            getIntent().getIntExtra(EXTRA_VIEW_DISTANCE, 80)));
        String selectedMasterHost = getIntent().getStringExtra(EXTRA_MASTER_SERVER_HOST);
        if (selectedMasterHost != null &&
            (selectedMasterHost.isEmpty() || selectedMasterHost.matches("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?")))
            masterServerHost = selectedMasterHost;
        int selectedMasterPort = getIntent().getIntExtra(EXTRA_MASTER_SERVER_PORT, 28910);
        if (selectedMasterPort >= 1 && selectedMasterPort <= 65535)
            masterServerPort = selectedMasterPort;
        File profileDirectory = new File(getFilesDir(), "profiles/" + profileId);
        if (!profileDirectory.exists())
            profileDirectory.mkdirs();
        appFilesPath = profileDirectory.getAbsolutePath();
        if ("gles".equals(getIntent().getStringExtra(EXTRA_RENDERER)))
            renderer = "gles";
        source = new GameSource(this, appFilesPath, gameDataUri);
        File result = new File(profileDirectory, "engine-exit");
        if (result.exists() && !result.delete()) Log.w("OpenXRay", "Cannot reset engine status");
        diagnostics.start(this, renderScale, viewDistance,
            getIntent().getStringExtra(PreparationService.JOB), "game");
        super.onCreate(savedInstanceState);
        if (mBrokenLibraries) return;
        startup = getLayoutInflater().inflate(R.layout.game_startup, mLayout, false);
        mLayout.addView(startup);
        TextView stage = startup.findViewById(R.id.startup_stage);
        stage.setText(R.string.startup_engine);
        started = SystemClock.elapsedRealtime();
    }

    @Override
    protected SDLSurface createSDLSurface(Context context) {
        ProfileSurface surface = new ProfileSurface(context);
        // SDL adds its SurfaceView to a RelativeLayout without layout params.
        // Once a fixed-size buffer is requested, SurfaceView's measured size can
        // otherwise collapse to the buffer dimensions as well.  Keep the View
        // full-screen so SurfaceFlinger upscales only the lower-resolution
        // buffer and Android continues to dispatch input across the whole screen.
        surface.setLayoutParams(new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (renderScale < 100) {
            DisplayMetrics metrics = new DisplayMetrics();
            ((WindowManager) context.getSystemService(Context.WINDOW_SERVICE))
                .getDefaultDisplay().getRealMetrics(metrics);
            int longSide = Math.max(metrics.widthPixels, metrics.heightPixels);
            int shortSide = Math.min(metrics.widthPixels, metrics.heightPixels);
            int width = Math.max(640, Math.round(longSide * renderScale / 200.0f) * 2);
            int height = Math.max(360, Math.round(shortSide * renderScale / 200.0f) * 2);
            surface.getHolder().setFixedSize(width, height);
        }
        return surface;
    }

    @Override
    protected String[] getLibraries() {
        return new String[] { "SDL2", "main" };
    }

    @Override
    protected String[] getArguments() {
        if ("gles".equals(renderer)) {
            try {
                File root = new File(appFilesPath, "xr-core-smoke/gamedata/shaders/gl");
                File stamp = new File(root, ".engine-build");
                String build = Long.toString(new File(getApplicationInfo().sourceDir).lastModified());
                if (!stamp.isFile() || !build.equals(new String(java.nio.file.Files.readAllBytes(stamp.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8))) {
                    installShaders("openxray/gl", root);
                    java.nio.file.Files.write(stamp.toPath(), build.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (java.io.IOException error) {
                Log.e("OpenXRay", "GL shader installation failed, using Vulkan", error);
                renderer = "vulkan";
            }
        }
        for (int i = 0; i < 3; i++) {
            final int partition = i;
            voices.execute(() -> warmNpcVoices(partition));
        }
        return new String[] {
            "--renderer", renderer,
            "--game-data-uri", gameDataUri,
            "--app-files-path", appFilesPath,
            "--profile-id", profileId,
            "--profile-name", profileName,
            "--render-scale", Integer.toString(renderScale),
            "--view-distance", Integer.toString(viewDistance),
            "--master-host", masterServerHost,
            "--master-port", Integer.toString(masterServerPort),
            "--engine-args", engineArguments
        };
    }

    private void warmNpcVoices(int partition) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        long start = SystemClock.elapsedRealtime();
        int count = 0;
        try (java.io.BufferedReader index = java.nio.file.Files.newBufferedReader(
                new File(appFilesPath, "assets-v1").toPath())) {
            String line;
            int item = 0;
            while (!Thread.currentThread().isInterrupted() && (line = index.readLine()) != null) {
                String[] fields = line.split("\t", 4);
                if (fields.length != 4 || !fields[2].startsWith("sounds/characters_voice/human") ||
                        !fields[2].endsWith(".ogg") || item++ % 3 != partition) continue;
                if (source.fetch(fields[2], fields[3], Long.parseLong(fields[0]), Long.parseLong(fields[1])))
                    count++;
            }
            Log.i("OpenXRay", "NPC voice cache worker " + partition + " files=" + count +
                    " ms=" + (SystemClock.elapsedRealtime() - start));
        } catch (java.io.IOException | NumberFormatException error) {
            Log.w("OpenXRay", "NPC voice prefetch unavailable", error);
        }
    }

    private void installShaders(String path, File destination) throws java.io.IOException {
        String[] children = getAssets().list(path);
        if (children != null && children.length > 0) {
            if (!destination.isDirectory() && !destination.mkdirs())
                throw new java.io.IOException("Cannot create " + destination);
            for (String child : children)
                installShaders(path + "/" + child, new File(destination, child.toLowerCase(java.util.Locale.ROOT)));
            return;
        }
        // Keep shaders supplied by the installation. Refresh only files we installed.
        File marker = new File(destination.getPath() + ".engine");
        if (destination.exists() && !marker.exists()) return;
        try (java.io.InputStream input = getAssets().open(path)) {
            marker.createNewFile();
            java.nio.file.Files.copy(input, destination.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Keeps SDL touch coordinates normalized to the full-screen View when
     * Android scales a lower-resolution fixed Surface buffer to that View. */
    private static final class ProfileSurface extends SDLSurface {
        ProfileSurface(Context context) {
            super(context);
        }

        @Override
        public boolean onTouch(View view, MotionEvent event) {
            int source = event.getSource();
            if (source == InputDevice.SOURCE_MOUSE ||
                source == (InputDevice.SOURCE_MOUSE | InputDevice.SOURCE_TOUCHSCREEN))
                return super.onTouch(view, event);

            int deviceId = event.getDeviceId();
            if (deviceId < 0)
                --deviceId;
            int action = event.getActionMasked();
            int width = Math.max(1, view.getWidth());
            int height = Math.max(1, view.getHeight());
            if (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_CANCEL) {
                int nativeAction = action == MotionEvent.ACTION_CANCEL ? MotionEvent.ACTION_UP : action;
                for (int index = 0; index < event.getPointerCount(); ++index)
                    forwardTouch(event, index, deviceId, nativeAction, width, height);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_DOWN ||
                action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_POINTER_DOWN) {
                int index = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_DOWN
                    ? 0 : event.getActionIndex();
                forwardTouch(event, index, deviceId, action, width, height);
            }
            return true;
        }

        private static void forwardTouch(MotionEvent event, int index, int deviceId,
            int action, int width, int height) {
            float pressure = Math.min(1.0f, event.getPressure(index));
            SDLActivity.onNativeTouch(deviceId, event.getPointerId(index), action,
                event.getX(index) / width, event.getY(index) / height, pressure);
        }
    }

    public boolean fetchAsset(String name, String id, long size, long modified) {
        return source.fetch(name, id, size, modified);
    }

    public int openGameDataFile(String path) {
        return source.openGameDataFile(path);
    }
}
