package io.github.aragamiz.sammihealthsync;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class HealthSyncJobService extends JobService {
    private static final int JOB_ID = 8201;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @Override
    public boolean onStartJob(JobParameters params) {
        executor.execute(() -> {
            try {
                SyncConfig cfg = SyncConfig.load(getApplicationContext());
                if (cfg.anyS2M() || cfg.anyM2S()) {
                    SyncCoordinator.runSync(getApplicationContext(), cfg, null);
                }
            } finally {
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }

    public static void scheduleOrCancel(Context ctx, int intervalMin) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        if (intervalMin <= 0) {
            js.cancel(JOB_ID);
            return;
        }
        long intervalMs = Math.max(15, intervalMin) * 60_000L;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, HealthSyncJobService.class))
                .setPeriodic(intervalMs)
                .setPersisted(true)
                .build();
        js.schedule(job);
    }
}
