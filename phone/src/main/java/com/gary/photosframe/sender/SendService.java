package com.gary.photosframe.sender;

import android.app.Notification;
import android.app.Service;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground work started from the app's own screen (allowed while it is visible):
 * - ADD: right after a share, makes each photo TV-sized and puts it in the Queue (Google Photos' permission to read
 *   a shared photo doesn't last), then tries the TV at once and leaves the rest to SendJob.
 * - SEND_NOW: the "Send now" button.
 */
public class SendService extends Service {
    static final String ADD = "add", SEND_NOW = "sendNow";
    static final String EXTRA_ALBUM_NAME = "albumName", EXTRA_ALBUM_KEY = "albumKey", EXTRA_ALBUM_LABEL = "albumLabel";
    private static final long MAX_ORIGINAL = 80L * 1024 * 1024;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private int jobs;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = Notes.progress(this, "Photos for the TV…", 0, 0);
        Notes.nm(this);
        if (Build.VERSION.SDK_INT >= 29) startForeground(Notes.ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(Notes.ONGOING, n);
        synchronized (this) { jobs++; }
        final Intent in = intent;
        worker.execute(() -> {
            try {
                if (in != null && ADD.equals(in.getAction())) add(in);
                sendNow();
            } catch (RuntimeException e) {
                Log.w("SendService", "failed: " + e);
            } finally { finishJob(); }
        });
        return START_NOT_STICKY;
    }

    private synchronized void finishJob() {
        if (--jobs <= 0) { jobs = 0; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
    }

    private void add(Intent in) {
        ClipData clip = in.getClipData();
        if (clip == null) return;
        List<Uri> uris = new ArrayList<>();
        for (int i = 0; i < clip.getItemCount(); i++) if (clip.getItemAt(i).getUri() != null) uris.add(clip.getItemAt(i).getUri());
        String name = in.getStringExtra(EXTRA_ALBUM_NAME), key = in.getStringExtra(EXTRA_ALBUM_KEY), label = in.getStringExtra(EXTRA_ALBUM_LABEL);
        File tmp = new File(getCacheDir(), "shrink.jpg");
        int ok = 0, bad = 0;
        for (int i = 0; i < uris.size(); i++) {
            Notes.nm(this).notify(Notes.ONGOING, Notes.progress(this, "Getting photos ready: " + (i + 1) + " of " + uris.size(), i, uris.size()));
            try {
                byte[] original;
                try (InputStream s = getContentResolver().openInputStream(uris.get(i))) {
                    if (s == null) throw new IOException("can't open");
                    original = Tv.readAll(s);
                }
                if (original.length > MAX_ORIGINAL) throw new IOException("too big");
                Shrink sh = new Shrink(original);
                if (!Queue.has(this, sh.name)) Queue.add(this, sh, sh.jpeg(tmp), name, key, label);
                ok++;
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                Log.w("SendService", "photo " + i + ": " + e);
                bad++;
            }
        }
        tmp.delete();
        SendJob.schedule(this);
        Log.i("SendService", "queued " + ok + (bad > 0 ? ", " + bad + " unreadable" : ""));
        if (bad > 0) Notes.show(this, bad + (bad == 1 ? " photo" : " photos") + " couldn't be read", "The others are on their way to the TV.");
    }

    private void sendNow() {
        int waiting = Queue.pending(this);
        if (waiting == 0) return;
        Sender.Result r = Sender.drain(this, Long.MAX_VALUE, (done, total) ->
                Notes.nm(this).notify(Notes.ONGOING, Notes.progress(this, "Sending to the TV: " + (done + 1) + " of " + total, done, total)));
        Notes.result(this, r);
        if (!r.reached && !r.busy)
            Notes.show(this, r.left + (r.left == 1 ? " photo is" : " photos are") + " ready for the TV",
                    "They go over by themselves when this phone is on the home Wi-Fi and the TV is on.");
        if (r.left == 0) SendJob.cancel(this); else SendJob.schedule(this);
    }
}
