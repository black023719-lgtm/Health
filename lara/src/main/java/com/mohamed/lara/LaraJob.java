package com.mohamed.lara;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Asks Lara for a check-in message and shows it as a notification. */
public class LaraJob extends JobService {
    @Override
    public boolean onStartJob(JobParameters p) {
        final String kind = p.getExtras().getString("kind", "check");
        new Thread(() -> {
            try {
                String msg = Lara.core(this).brief(kind, false);
                if (msg != null) Lara.notifyLara(this, msg);
            } catch (Exception ignored) { }
            jobFinished(p, false);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters p) { return false; }
}
