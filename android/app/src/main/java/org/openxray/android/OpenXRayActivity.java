package org.openxray.android;

import android.content.Context;
import android.database.Cursor;
import android.util.DisplayMetrics;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import org.libsdl.app.SDLActivity;
import org.libsdl.app.SDLSurface;

import java.io.File;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import android.util.Log;
import android.widget.Toast;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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

    private final CancellationSignal scanCancellation = new CancellationSignal();
    private volatile int directories, fileCount, processed, total;
    private volatile String currentPath = "";
    private volatile long lastChange;
    private long started, lastReport;
    private View startup;
    private TextView stage, details, elapsed;
    private ProgressBar bar;

    // SDL runs discovery on a worker. Keep the UI and periodic log alive even
    // while Android's document provider is blocking a single directory query.
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (startup == null) return;
            long now = SystemClock.elapsedRealtime();
            long seconds = (now - started) / 1000;
            long idle = (now - lastChange) / 1000;
            int count = total;
            String title;
            if (count < 0) title = getString(R.string.startup_engine);
            else if (count == 0) title = getString(R.string.startup_scan, directories, fileCount);
            else if (processed < 0) title = getString(R.string.startup_index);
            else title = getString(R.string.startup_import, processed, count);
            stage.setText(title);
            bar.setIndeterminate(count <= 0 || processed < 0);
            if (count > 0 && processed >= 0) {
                bar.setMax(count);
                bar.setProgress(processed);
            }
            String path = currentPath;
            details.setText(count == 0 && path.isEmpty() ? getString(R.string.startup_root) : path);
            elapsed.setText(idle >= 30 ? getString(R.string.startup_slow, idle) :
                getString(R.string.startup_elapsed, seconds / 60, seconds % 60));
            if (lastReport == 0 || now - lastReport >= 3000) {
                Log.i("OpenXRay", "Startup " + seconds + "s idle=" + idle + "s " + title + " " + path);
                lastReport = now;
            }
            startup.postDelayed(this, 400);
        }
    };

    // Called via JNI on the first successful Vulkan present.
    public void firstFrameReady() {
        runOnUiThread(() -> {
            if (startup == null) return;
            Log.i("OpenXRay", "First Vulkan frame after " + (SystemClock.elapsedRealtime() - started) + " ms");
            startup.removeCallbacks(tick);
            startup.setVisibility(View.GONE);
            startup = null;
        });
    }

    @Override
    protected void onDestroy() {
        scanCancellation.cancel();
        if (startup != null) startup.removeCallbacks(tick);
        try {
            super.onDestroy();
        } finally {
            diagnostics.stop();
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
        diagnostics.start(this, renderScale, viewDistance);
        super.onCreate(savedInstanceState);
        if (mBrokenLibraries) return;
        startup = getLayoutInflater().inflate(R.layout.game_startup, mLayout, false);
        mLayout.addView(startup);
        stage = startup.findViewById(R.id.startup_stage);
        details = startup.findViewById(R.id.startup_details);
        elapsed = startup.findViewById(R.id.startup_time);
        bar = startup.findViewById(R.id.startup_bar);
        started = lastChange = SystemClock.elapsedRealtime();
        tick.run();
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
        return new String[] {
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

    private final Map<String, LooseGameData.Entry> documents = new HashMap<>();

    // Called on the SDL worker thread once the native layout detector has
    // selected one game root. The empty prefix represents a direct gamedata pick.
    public boolean syncLooseGameData(String prefix) {
        try {
            Map<String, LooseGameData.Entry> assets = new HashMap<>();
            for (Map.Entry<String, LooseGameData.Entry> item : documents.entrySet()) {
                if (item.getValue().size == -2) continue;
                String path = item.getKey();
                if (!path.regionMatches(true, 0, prefix, 0, prefix.length())) continue;
                String name = path.substring(prefix.length()).toLowerCase(Locale.ROOT);
                if (name.equals("android_smoke.txt") || name.equals("thumbs.db") ||
                        name.endsWith("/thumbs.db")) continue;
                if (assets.put(name, item.getValue()) != null)
                    throw new IOException("Case collision in gamedata: " + name);
            }
            Uri tree = Uri.parse(gameDataUri);
            currentPath = "";
            processed = -1;
            total = assets.size();
            lastChange = SystemClock.elapsedRealtime();
            int copied = LooseGameData.sync(new File(appFilesPath).toPath(), gameDataUri + "\n" + prefix,
                assets, new LooseGameData.Source() {
                    public InputStream open(String id) throws IOException {
                        scanCancellation.throwIfCanceled();
                        return getContentResolver().openInputStream(
                            DocumentsContract.buildDocumentUriUsingTree(tree, id));
                    }
                    public void checkCancelled() { scanCancellation.throwIfCanceled(); }
                    public void progress(int completed, int count) {
                        processed = completed;
                        lastChange = SystemClock.elapsedRealtime();
                    }
                });
            total = -1;
            lastChange = SystemClock.elapsedRealtime();
            Log.i("OpenXRay", "gamedata ready: files=" + assets.size() + " copied=" + copied);
            return true;
        } catch (IOException | RuntimeException e) {
            if (scanCancellation.isCanceled()) return false;
            Log.e("OpenXRay", "gamedata import failed", e);
            runOnUiThread(() -> Toast.makeText(this,
                "Ошибка подготовки gamedata. Проверьте свободное место и сохраните журнал.",
                Toast.LENGTH_LONG).show());
            return false;
        } finally {
            documents.clear();
        }
    }

    /** Returns flat type/size/name triples, or null when the persisted tree cannot be read. */
    public String[] listGameDataDirectory(String relativePath) {
        if (scanCancellation.isCanceled()) return null;
        currentPath = relativePath;
        long before = lastChange = SystemClock.elapsedRealtime();
        Uri directory = resolveGameDataDocument(relativePath);
        if (directory == null) {
            return null;
        }

        List<String> names = new ArrayList<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
            directory,
            DocumentsContract.getDocumentId(directory)
        );
        String[] projection = {
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        try (Cursor cursor = getContentResolver().query(children, projection, null, null, null, scanCancellation)) {
            if (cursor == null) {
                return null;
            }
            while (cursor.moveToNext()) {
                scanCancellation.throwIfCanceled();
                String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) {
                    boolean directoryEntry = DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(1));
                    long size = cursor.isNull(2) ? -1 : cursor.getLong(2);
                    if (name.equals(".") || name.equals("..") || name.contains("/") ||
                            name.contains("\\") || name.indexOf(0) >= 0) return null;
                    String path = relativePath.isEmpty() ? name : relativePath + "/" + name;
                    documents.put(path, new LooseGameData.Entry(cursor.getString(3),
                        directoryEntry ? -2 : size, cursor.isNull(4) ? 0 : cursor.getLong(4)));
                    if (!directoryEntry) ++fileCount;
                    if ((fileCount & 127) == 0) lastChange = SystemClock.elapsedRealtime();
                    // Flat triples keep the JNI boundary dependency-free and avoid
                    // delimiter escaping for user-controlled display names.
                    names.add(directoryEntry ? "d" : "f");
                    names.add(Long.toString(size));
                    names.add(name);
                }
            }
        } catch (RuntimeException exception) {
            if (!scanCancellation.isCanceled()) {
                Log.e("OpenXRay", "Directory query failed: " + relativePath, exception);
                runOnUiThread(() -> Toast.makeText(this, R.string.startup_access, Toast.LENGTH_LONG).show());
            }
            return null;
        }
        ++directories;
        lastChange = SystemClock.elapsedRealtime();
        if (lastChange - before >= 1000)
            Log.w("OpenXRay", "Slow SAF directory " + relativePath + " ms=" + (lastChange - before));

        List<String[]> entries = new ArrayList<>();
        for (int index = 0; index < names.size(); index += 3) {
            entries.add(new String[] { names.get(index), names.get(index + 1), names.get(index + 2) });
        }
        Collections.sort(entries, (left, right) -> String.CASE_INSENSITIVE_ORDER.compare(left[2], right[2]));
        List<String> sorted = new ArrayList<>(names.size());
        for (String[] entry : entries) {
            Collections.addAll(sorted, entry);
        }
        return sorted.toArray(new String[0]);
    }

    /**
     * Opens a file below the selected tree and transfers ownership of the read-only
     * descriptor to native code. Native code must close every non-negative result.
     */
    public int openGameDataFile(String relativePath) {
        Uri document = resolveGameDataDocument(relativePath);
        if (document == null) {
            return -1;
        }

        try (ParcelFileDescriptor descriptor = getContentResolver().openFileDescriptor(document, "r")) {
            return descriptor == null ? -1 : descriptor.detachFd();
        } catch (IOException | RuntimeException exception) {
            return -1;
        }
    }

    private Uri resolveGameDataDocument(String relativePath) {
        if (gameDataUri.isEmpty()) {
            return null;
        }

        Uri tree = Uri.parse(gameDataUri);
        final String rootId;
        try {
            rootId = DocumentsContract.getTreeDocumentId(tree);
        } catch (IllegalArgumentException exception) {
            return null;
        }

        LooseGameData.Entry cached = documents.get(relativePath);
        if (cached != null) return DocumentsContract.buildDocumentUriUsingTree(tree, cached.id);
        Uri current = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        String normalized = relativePath == null ? "" : relativePath.replace('\\', '/');
        for (String segment : normalized.split("/")) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                return null;
            }
            current = findChildDocument(current, segment);
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private Uri findChildDocument(Uri parent, String displayName) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
            parent,
            DocumentsContract.getDocumentId(parent)
        );
        String[] projection = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
        };
        try (Cursor cursor = getContentResolver().query(children, projection, null, null, null)) {
            if (cursor == null) {
                return null;
            }
            while (cursor.moveToNext()) {
                String childName = cursor.getString(1);
                if (childName != null && childName.equalsIgnoreCase(displayName)) {
                    return DocumentsContract.buildDocumentUriUsingTree(parent, cursor.getString(0));
                }
            }
        } catch (RuntimeException exception) {
            return null;
        }
        return null;
    }

}
