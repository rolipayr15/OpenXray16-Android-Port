package org.openxray.android;

import android.app.*;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.*;
import android.widget.*;
import java.util.UUID;

// A visible client of the service. Leaving this screen never cancels the import.
public final class PreparationActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean waitingPermission, requested, launched, resumed;
    private TextView stage, details, elapsed;
    private ProgressBar bar;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.game_startup);
        stage = findViewById(R.id.startup_stage);
        details = findViewById(R.id.startup_details);
        elapsed = findViewById(R.id.startup_time);
        bar = findViewById(R.id.startup_bar);
        stage.setText(R.string.startup_root);
        Intent intent = getIntent();
        if (!intent.hasExtra(PreparationService.JOB))
            intent.putExtra(PreparationService.JOB, UUID.randomUUID().toString());
        if (saved != null) waitingPermission = saved.getBoolean("waiting");
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("waiting", waitingPermission);
        super.onSaveInstanceState(out);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (!waitingPermission) tick.run();
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(tick);
        super.onPause();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        waitingPermission = false;
        getIntent().putExtra("asked", true);
        if (resumed) tick.run();
    }

    private void startGame() {
        if (launched) return;
        launched = true;
        getSystemService(NotificationManager.class).cancel(PreparationService.NOTICE);
        startActivity(new Intent(getIntent()).setClass(this, OpenXRayActivity.class).setFlags(0));
        finish();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed || isFinishing() || launched) return;
            Intent intent = getIntent();
            PreparationService.Job job = PreparationService.current;
            boolean sameJob = job != null && job.id.equals(intent.getStringExtra(PreparationService.JOB));
            if (job != null && !job.finished) {
                if (!job.uri.equals(intent.getStringExtra(OpenXRayActivity.EXTRA_GAME_DATA_URI)) ||
                    !job.profile.equals(intent.getStringExtra(OpenXRayActivity.EXTRA_PROFILE_ID))) {
                    Toast.makeText(PreparationActivity.this, "Сначала дождитесь подготовки другого профиля",
                        Toast.LENGTH_LONG).show();
                    finish();
                    return;
                }
                intent.putExtra(PreparationService.JOB, job.id);
                intent.removeExtra(PreparationService.REFRESH);
                GameSource s = job.source;
                stage.setText(job.status(PreparationActivity.this));
                details.setText(s.currentPath);
                int count = s.total;
                bar.setIndeterminate(count <= 0 || s.processed < 0);
                if (count > 0 && s.processed >= 0) {
                    bar.setMax(count);
                    bar.setProgress(s.processed);
                }
                long now = SystemClock.elapsedRealtime();
                long seconds = (now - job.started) / 1000;
                long idle = (now - s.lastChange) / 1000;
                elapsed.setText(idle >= 30 ? getString(R.string.startup_slow, idle) :
                    getString(R.string.startup_elapsed, seconds / 60, seconds % 60));
            } else if (sameJob && job.error != null) {
                stage.setText(job.error);
                bar.setVisibility(android.view.View.GONE);
                details.setText("");
                elapsed.setText("");
                return;
            } else if ((!intent.getBooleanExtra(PreparationService.REFRESH, false) || sameJob)
                    && PreparationService.ready(PreparationActivity.this, intent)) {
                startGame();
                return;
            } else if (!requested) {
                if (Build.VERSION.SDK_INT >= 33 && !intent.getBooleanExtra("asked", false) &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                    waitingPermission = true;
                    requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
                    return;
                }
                requested = true;
                startForegroundService(new Intent(intent).setClass(PreparationActivity.this,
                    PreparationService.class).setFlags(0));
            }
            main.postDelayed(this, 400);
        }
    };
}
