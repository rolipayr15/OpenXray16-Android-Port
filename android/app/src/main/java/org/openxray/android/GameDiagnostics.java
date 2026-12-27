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

    void start(Context context, int scale, int distance) {
        File dir = directory(context);
        int pid = Process.myPid();
        long start = System.currentTimeMillis();
        try {
            if (!dir.isDirectory() && !dir.mkdirs())
                throw new IOException("Cannot create log directory");
            for (String name : LOGS) {
                File file = new File(dir, name);
                if (file.exists() && !file.delete())
                    throw new IOException("Cannot rotate logs");
            }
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

    void stop() {
        stopped = true;
        java.lang.Process process = reader;
        if (process != null) process.destroy();
    }

    static boolean available(Context context) {
        return new File(directory(context), "session").isFile();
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
        File dir = directory(context);
        try (DataInputStream meta = new DataInputStream(new FileInputStream(new File(dir, "session")));
             OutputStream out = context.getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) throw new IOException("Cannot open destination");
            int pid = meta.readInt();
            long start = meta.readLong();
            String info = meta.readUTF() + "pid=" + pid + "\nstartEpochMs=" + start + "\n";
            try (ZipOutputStream zip = new ZipOutputStream(out)) {
                for (String name : LOGS) {
                    File file = new File(dir, name);
                    if (file.isFile()) {
                        try (FileInputStream in = new FileInputStream(file)) {
                            copy(zip, name, in);
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= 30) {
                    ActivityManager am = context.getSystemService(ActivityManager.class);
                    for (ApplicationExitInfo exit : am.getHistoricalProcessExitReasons(null, pid, 5)) {
                        if (exit.getTimestamp() < start) continue;
                        info += "exitReason=" + exit.getReason() + "\nstatus=" + exit.getStatus()
                            + "\npssKiB=" + exit.getPss() + "\nrssKiB=" + exit.getRss() + "\n";
                        try (InputStream trace = exit.getTraceInputStream()) {
                            if (trace != null) copy(zip, "exit.trace", trace);
                        }
                        break;
                    }
                }
                copy(zip, "session.txt", new ByteArrayInputStream(info.getBytes(StandardCharsets.UTF_8)));
            }
        }
    }
}
