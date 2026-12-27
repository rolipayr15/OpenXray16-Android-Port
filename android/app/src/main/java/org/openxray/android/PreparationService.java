package org.openxray.android;

import android.app.*;
import android.content.*;
import android.os.*;
import android.util.Log;
import java.io.*;
import java.nio.file.*;

public final class PreparationService extends Service {
    private static final String CHANNEL = "game-import";
    static final int NOTICE = 42;
    static final String REFRESH = "refresh-cache";
    static final String JOB = "preparation-id";
    static Job current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Job running;
    private final GameDiagnostics diagnostics = new GameDiagnostics();

    static final class Job {
        final String id, uri, profile;
        final File dir;
        final GameSource source;
        final Intent launch;
        final long started = SystemClock.elapsedRealtime();
        boolean finished;
        String error;

        Job(Context context, Intent intent) {
            launch = new Intent(intent).setClass(context, PreparationActivity.class);
            launch.removeExtra(REFRESH);
            id = intent.getStringExtra(JOB);
            uri = intent.getStringExtra(OpenXRayActivity.EXTRA_GAME_DATA_URI);
            profile = intent.getStringExtra(OpenXRayActivity.EXTRA_PROFILE_ID);
            dir = directory(context, profile);
            source = new GameSource(context, dir.getPath(), uri);
        }

        String status(Context context) {
            if (finished) return error == null ? "Ресурсы готовы · Открыть игру" : error;
            if (source.total < 0) return context.getString(R.string.startup_engine);
            if (source.total == 0)
                return context.getString(R.string.startup_scan, source.directories, source.fileCount);
            if (source.processed < 0) return context.getString(R.string.startup_index);
            return context.getString(R.string.startup_import, source.processed, source.total);
        }
    }

    private static File directory(Context context, String profile) {
        if (profile == null || !profile.matches("[A-Za-z0-9_-]+"))
            throw new IllegalArgumentException("Invalid profile");
        return new File(context.getFilesDir(), "profiles/" + profile);
    }

    static boolean ready(Context context, Intent intent) {
        String profile = intent.getStringExtra(OpenXRayActivity.EXTRA_PROFILE_ID);
        File dir = directory(context, profile);
        return new File(dir, "layout-v1").length() > 0 && new File(dir, "assets-v1").isFile() &&
            new File(dir, "xr-core-smoke/gamedata").isDirectory() &&
            intent.getStringExtra(OpenXRayActivity.EXTRA_GAME_DATA_URI).equals(
                context.getSharedPreferences("prepared-v1", MODE_PRIVATE).getString(profile, null));
    }

    private Notification notification(Job job) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
            new Intent(job.launch).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name) + " · " +
                job.launch.getStringExtra(OpenXRayActivity.EXTRA_PROFILE_NAME))
            .setContentText(job.status(this)).setContentIntent(open)
            .setOnlyAlertOnce(true).setOngoing(!job.finished).setAutoCancel(job.finished);
        if (!job.finished) {
            int total = job.source.total;
            builder.setProgress(Math.max(0, total), Math.max(0, job.source.processed),
                total <= 0 || job.source.processed < 0);
            if (Build.VERSION.SDK_INT >= 31)
                builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        } else {
            builder.setSmallIcon(job.error == null ? android.R.drawable.stat_sys_download_done :
                android.R.drawable.stat_notify_error);
        }
        return builder.build();
    }

    private final Runnable report = new Runnable() {
        @Override public void run() {
            if (running == null) return;
            Log.i("OpenXRay", running.status(PreparationService.this) + " " + running.source.currentPath);
            notifyStatus(running);
            main.postDelayed(this, 2000);
        }
    };

    private void notifyStatus(Job job) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                == android.content.pm.PackageManager.PERMISSION_GRANTED)
            getSystemService(NotificationManager.class).notify(NOTICE, notification(job));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (running != null) return START_NOT_STICKY;
        Job job = new Job(this, intent);
        current = running = job;
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(CHANNEL, "Подготовка игровых ресурсов", NotificationManager.IMPORTANCE_LOW));
        try {
            startForeground(NOTICE, notification(job));
        } catch (RuntimeException e) {
            Log.e("OpenXRay", "Cannot start data sync", e);
            job.error = "Android ограничил фоновую работу. Повторите запуск из лаунчера.";
            job.finished = true;
            running = null;
            stopSelf();
            return START_NOT_STICKY;
        }
        diagnostics.start(this, intent.getIntExtra(OpenXRayActivity.EXTRA_RENDER_SCALE, 100),
            intent.getIntExtra(OpenXRayActivity.EXTRA_VIEW_DISTANCE, 100), job.id, "prepare");
        main.postDelayed(report, 1000);
        new Thread(() -> prepare(job), "game-import").start();
        return START_NOT_STICKY;
    }

    private void prepare(Job job) {
        String error = null;
        try {
            SharedPreferences prefs = getSharedPreferences("prepared-v1", MODE_PRIVATE);
            if (!prefs.edit().remove(job.profile).commit()) throw new IOException("Cannot invalidate index");
            Files.createDirectories(job.dir.toPath());
            Path temp = job.dir.toPath().resolve("layout-part");
            Files.deleteIfExists(temp);
            System.loadLibrary("SDL2");
            System.loadLibrary("main");
            if (!job.source.prepare(temp.toString())) throw new IOException("Import failed");
            job.source.scanCancellation.throwIfCanceled();
            Files.move(temp, job.dir.toPath().resolve("layout-v1"),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            if (!prefs.edit().putString(job.profile, job.uri).commit())
                throw new IOException("Cannot commit index");
        } catch (IOException | RuntimeException | LinkageError e) {
            Log.e("OpenXRay", "Preparation failed", e);
            error = job.source.failure != null ? job.source.failure :
                "Подготовка не удалась. Проверьте папку игры и сохраните ZIP в лаунчере.";
        }
        String result = error;
        main.post(() -> finishJob(job, result));
    }

    private void finishJob(Job job, String error) {
        if (job != running) return;
        main.removeCallbacks(report);
        job.error = error;
        job.finished = true;
        running = null;
        diagnostics.record((error == null ? "ready" : error) + " elapsedMs=" +
            (SystemClock.elapsedRealtime() - job.started) + " files=" + job.source.fileCount);
        diagnostics.stop();
        stopForeground(STOP_FOREGROUND_DETACH);
        notifyStatus(job);
        stopSelf();
    }

    @Override public void onTimeout(int startId, int fgsType) {
        if (running != null) {
            running.source.scanCancellation.cancel();
            finishJob(running, "Лимит фоновой работы Android. Запустите подготовку повторно.");
        }
    }

    @Override public void onDestroy() {
        main.removeCallbacks(report);
        if (running != null) {
            running.source.scanCancellation.cancel();
            running.error = "Подготовка прервана";
            running.finished = true;
            running = null;
        }
        diagnostics.stop();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
