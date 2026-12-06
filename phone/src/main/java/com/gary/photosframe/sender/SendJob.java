package com.gary.photosframe.sender;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

/**
 * Sends the queue in the background whenever the phone is on Wi-Fi (JobScheduler, never WorkManager: no libraries).
 * Two jobs: "soon" right after a share (Wi-Fi, no wait), and a periodic one every ~15 min on Wi-Fi while anything
 * waits, which also survives a restart. Each run sends for up to 8 min (the system's job time limit is 10), then
 * asks to run again. Cancelled once the queue is empty.
 */
public class SendJob extends JobService {
    private static final int SOON = 1, PERIODIC = 2;
    private static final long RUN_MS = 8 * 60 * 1000;

    static void schedule(Context ctx) {
        JobScheduler js = ctx.getSystemService(JobScheduler.class);
        ComponentName me = new ComponentName(ctx, SendJob.class);
        js.schedule(new JobInfo.Builder(SOON, me).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED).build());
        if (js.getPendingJob(PERIODIC) == null)
            js.schedule(new JobInfo.Builder(PERIODIC, me).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPeriodic(15 * 60 * 1000).setPersisted(true).build());
    }

    static void cancel(Context ctx) { ctx.getSystemService(JobScheduler.class).cancelAll(); }

    @Override public boolean onStartJob(JobParameters params) {
        if (Queue.pending(this) == 0) { cancel(this); return false; }
        new Thread(() -> {
            Sender.Result r = Sender.drain(this, System.currentTimeMillis() + RUN_MS, null);
            Log.i("SendJob", "job " + params.getJobId() + ": sent " + r.sent + ", already " + r.already + ", left " + r.left
                    + (r.reached ? "" : " (TV not reachable)"));
            Notes.result(this, r);
            if (r.left == 0) cancel(this);
            // More left and the TV answered (time ran out): run again soon. Otherwise the periodic job tries later.
            jobFinished(params, r.left > 0 && r.reached && !r.full && params.getJobId() == SOON);
        }, "send-job").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) { return true; }   // Wi-Fi lost: try again later
}
