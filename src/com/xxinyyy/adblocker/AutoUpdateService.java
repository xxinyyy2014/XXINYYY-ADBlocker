package com.xxinyyy.adblocker;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;

public class AutoUpdateService extends JobService {
    @Override public boolean onStartJob(final JobParameters params) {
        final AdBlockEngine engine = AdBlockEngine.get(this);
        if (!engine.isAutoUpdateEnabled()) {
            jobFinished(params, false);
            return false;
        }
        final Handler handler = new Handler(Looper.getMainLooper());
        engine.runAutoUpdate(new Runnable() {
            @Override public void run() {
                handler.post(new Runnable() {
                    @Override public void run() {
                        jobFinished(params, false);
                    }
                });
            }
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        return true;
    }
}
