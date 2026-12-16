package com.gakiji.aiaccount;

import android.app.job.JobParameters;
import android.app.job.JobService;

public final class PluginJob extends JobService {
    private Thread worker;

    @Override public boolean onStartJob(JobParameters params) {
        worker = new Thread(() -> {
            try {
                for (var plugin : Plugins.installed(this)) {
                    if (Thread.currentThread().isInterrupted()) break;
                    if (plugin.http()) Plugins.refresh(this, plugin, true);
                }
            } finally {
                runOnMain(params);
            }
        }, "plugin-settlement");
        worker.start();
        return true;
    }

    private void runOnMain(JobParameters params) {
        Thread completed = Thread.currentThread();
        getMainExecutor().execute(() -> {
            if (worker != completed) return;
            worker = null;
            jobFinished(params, false);
        });
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (worker != null) worker.interrupt();
        worker = null;
        return true;
    }
}
