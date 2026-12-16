package com.gakiji.aiaccount;

import android.app.job.JobParameters;
import android.app.job.JobService;

public final class RuleJob extends JobService {
    private JobParameters running;

    @Override public boolean onStartJob(JobParameters params) {
        running = params;
        RuleSync.start(this,false,() -> getMainExecutor().execute(() -> {
            if (running == params) {
                running = null;
                jobFinished(params,false);
            }
        }));
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        running = null;
        return true;
    }
}
