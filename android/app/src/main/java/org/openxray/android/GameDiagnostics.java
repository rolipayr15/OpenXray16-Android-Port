package org.openxray.android;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class GameDiagnostics {
    private static final String TAG = "OpenXRay";
    private static final int LIMIT = 2 * 1024 * 1024;
    private static final String[] LOGS = {"start.log", "previous.log", "latest.log"};
    private volatile boolean stopped;
    private volatile java.lang.Process reader;

    private static File directory(Context context) {
        return new File(context.getNoBackupFilesDir(), "game-logs");
    }

    private static final int HISTORY = 5;
    private File sessionDir;

    private static List<File> history(Context context) {
        File root = directory(context);
        File[] children = root.listFiles(f -> f.isDirectory() && f.getName().startsWith("run-"));
        List<File> runs = children == null ? new ArrayList<>() : new ArrayList<>(Arrays.asList(children));
        runs.sort((a, b) -> b.getName().compareTo(a.getName()));
        return runs;
    }

    private static void prune(Context context) throws IOException {
        List<File> runs = history(context);
        for (int i = HISTORY; i < runs.size(); ++i) {
            File old = runs.get(i);
            for (String phase : new String[]{"prepare", "game"}) {
                File dir = new File(old, phase);
                File[] files = dir.listFiles();
                if (files != null)
                    for (File file : files) java.nio.file.Files.deleteIfExists(file.toPath());
                java.nio.file.Files.deleteIfExists(dir.toPath());
            }
            java.nio.file.Files.deleteIfExists(old.toPath());
        }
    }

    void start(Context context, int scale, int distance, String job, String phase) {
        int pid = Process.myPid();
        long start = System.currentTimeMillis();
        try {
            if (job == null || !job.matches("[a-zA-Z0-9-]+")) job = UUID.randomUUID().toString();
            File run = new File(directory(context), "run-" + start + "-" + job);
            if ("game".equals(phase)) {
                for (File candidate : history(context))
                    if (candidate.getName().endsWith("-" + job) && !new File(candidate, phase).exists()) {
                        run = candidate;
                        break;
                    }
            }
            File dir = new File(run, phase);
            if (!dir.mkdirs()) throw new IOException("Cannot create session");
            sessionDir = dir;
            prune(context);
            try (DataOutputStream meta = new DataOutputStream(
                    new FileOutputStream(new File(dir, "session")))) {
                meta.writeInt(pid);
                meta.writeLong(start);
                meta.writeUTF("device=" + Build.MANUFACTURER + " " + Build.MODEL + " " + Build.DEVICE
                    + "\napi=" + Build.VERSION.SDK_INT + "\nscale=" + scale + "\ndistance=" + distance
                    + "\nbuild=" + context.getString(R.string.diagnostic_build) + "\n");
            }
            new Thread(() -> capture(dir, pid), "game-log").start();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Diagnostics unavailable", e);
        }
    }

    private void capture(File dir, int pid) {
        try {
            reader = new ProcessBuilder("logcat", "--pid=" + pid, "-v", "threadtime", "-T", "1",
                "OpenXRay:V", "SDL:V", "AndroidRuntime:E", "libc:F", "vulkan:V", "*:W")
                .redirectErrorStream(true).start();
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(
                    reader.getInputStream(), StandardCharsets.UTF_8))) {
                File current = new File(dir, LOGS[0]);
                while (!stopped) {
                    int bytes = 0;
                    try (FileOutputStream stream = new FileOutputStream(current)) {
                        while (!stopped && bytes < LIMIT) {
                            String line = lines.readLine();
                            if (line == null) return;
                            byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
                            stream.write(data);
                            bytes += data.length;
                        }
                    }
                    if (current.getName().equals(LOGS[2]) &&
                            !current.renameTo(new File(dir, LOGS[1])))
                        throw new IOException("Cannot rotate tail");
                    current = new File(dir, LOGS[2]);
                }
            }
        } catch (IOException | RuntimeException e) {
            if (!stopped) Log.w(TAG, "Cannot read application log", e);
        } finally {
            stop();
        }
    }

    void record(String result) {
        if (sessionDir == null) return;
        try (FileOutputStream stream = new FileOutputStream(new File(sessionDir, "result.txt"))) {
            stream.write(result.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "Cannot write exit status", e);
        }
    }

    void stop() {
        stopped = true;
        java.lang.Process process = reader;
        if (process != null) process.destroy();
    }

    static boolean available(Context context) {
        return !history(context).isEmpty() || new File(directory(context), "session").isFile();
    }

    private static void copy(ZipOutputStream zip, String name, InputStream input) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        byte[] buffer = new byte[16384];
        int remaining = LIMIT + 16384;
        while (remaining > 0) {
            int n = input.read(buffer, 0, Math.min(remaining, buffer.length));
            if (n <= 0) break;
            zip.write(buffer, 0, n);
            remaining -= n;
        }
        zip.closeEntry();
    }

    static void export(Context context, Uri uri) throws IOException {
        try (OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("Cannot open destination");
            try (ZipOutputStream zip = new ZipOutputStream(out)) {
                long until = Long.MAX_VALUE;
                for (File run : history(context)) {
                    for (String phase : new String[]{"game", "prepare"}) {
                        File dir = new File(run, phase);
                        if (!new File(dir, "session").isFile()) continue;
                        until = exportSession(context, zip, dir, run.getName() + "/" + phase + "/", until);
                    }
                }
                File old = directory(context);
                if (new File(old, "session").isFile())
                    exportSession(context, zip, old, "legacy/", until);
            }
        }
    }

    private static long exportSession(Context context, ZipOutputStream zip, File dir, String prefix,
            long until) throws IOException {
        try (DataInputStream meta = new DataInputStream(new FileInputStream(new File(dir, "session")))) {
            int pid = meta.readInt();
            long start = meta.readLong();
            String info = meta.readUTF() + "pid=" + pid + "\nstartEpochMs=" + start + "\n";
            for (String name : new String[]{"start.log", "previous.log", "latest.log", "result.txt"}) {
                File file = new File(dir, name);
                if (!file.isFile()) continue;
                try (FileInputStream in = new FileInputStream(file)) {
                    copy(zip, prefix + name, in);
                } catch (FileNotFoundException rotated) {
                    Log.w(TAG, "Log rotated during export", rotated);
                }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                ActivityManager am = context.getSystemService(ActivityManager.class);
                for (ApplicationExitInfo exit : am.getHistoricalProcessExitReasons(null, pid, 10)) {
                    if (exit.getTimestamp() < start || exit.getTimestamp() >= until) continue;
                    info += "exitReason=" + exit.getReason() + "\nstatus=" + exit.getStatus()
                        + "\npssKiB=" + exit.getPss() + "\nrssKiB=" + exit.getRss() + "\n";
                    try (InputStream trace = exit.getTraceInputStream()) {
                        if (trace != null) copy(zip, prefix + "exit.trace", trace);
                    } catch (IOException unavailable) {
                        Log.w(TAG, "System trace unavailable", unavailable);
                    }
                    break;
                }
            }
            copy(zip, prefix + "session.txt", new ByteArrayInputStream(info.getBytes(StandardCharsets.UTF_8)));
            return start;
        }
    }
}
