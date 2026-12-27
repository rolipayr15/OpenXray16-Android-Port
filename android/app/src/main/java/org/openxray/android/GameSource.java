package org.openxray.android;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;


import java.io.File;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import android.util.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class GameSource {
    private final Context context;
    private final String appFilesPath, gameDataUri;
    final CancellationSignal scanCancellation = new CancellationSignal();
    volatile int directories, fileCount, processed, total;
    volatile String currentPath = "";
    volatile long lastChange = SystemClock.elapsedRealtime();
    String failure;

    GameSource(Context context, String path, String uri) {
        this.context = context.getApplicationContext();
        appFilesPath = path;
        gameDataUri = uri;
    }

    native boolean prepare(String destination);

    boolean fetch(String name, String id, long size, long modified) {
        try {
            Uri tree = Uri.parse(gameDataUri);
            LooseGameData.fetch(new File(appFilesPath).toPath(), name,
                new LooseGameData.Entry(id, size, modified), new LooseGameData.Source() {
                    public InputStream open(String doc) throws IOException {
                        return context.getContentResolver().openInputStream(
                            DocumentsContract.buildDocumentUriUsingTree(tree, doc));
                    }
                    public void progress(int completed, int count) { }
                });
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e("OpenXRay", "Cannot cache " + name, e);
            return false;
        }
    }

    private final Map<String, LooseGameData.Entry> documents = new LinkedHashMap<>();

    // Called on the preparation service worker thread once the native layout detector has
    // selected one game root. The empty prefix represents a direct gamedata pick.
    public boolean syncLooseGameData(String prefix) {
        try {
            Map<String, LooseGameData.Entry> assets = new LinkedHashMap<>();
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
            long begin = SystemClock.elapsedRealtime();
            int workers = Math.min(4, Math.max(2, Runtime.getRuntime().availableProcessors() / 2));
            Log.i("OpenXRay", "Import workers=" + workers + " files=" + total);
            int copied = LooseGameData.sync(new File(appFilesPath).toPath(), gameDataUri + "\n" + prefix,
                assets, new LooseGameData.Source() {
                    public boolean deferred() { return true; }
                    public int workers() { return workers; }
                    public InputStream open(String id) throws IOException {
                        scanCancellation.throwIfCanceled();
                        return context.getContentResolver().openInputStream(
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
            Log.i("OpenXRay", "gamedata ready: files=" + assets.size() + " copied=" + copied +
                " elapsedMs=" + (lastChange - begin));
            return true;
        } catch (IOException | RuntimeException e) {
            if (scanCancellation.isCanceled()) return false;
            Log.e("OpenXRay", "gamedata import failed", e);
            failure = "Ошибка подготовки gamedata. Проверьте свободное место и доступ к файлам.";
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
        try (Cursor cursor = context.getContentResolver().query(children, projection, null, null, null, scanCancellation)) {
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
                failure = context.getString(R.string.startup_access);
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

        try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(document, "r")) {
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
        try (Cursor cursor = context.getContentResolver().query(children, projection, null, null, null)) {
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
