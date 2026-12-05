package com.gary.photosframe.sender;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Sends shared photos to the TV one at a time, in the background with a progress notification, so the owner can
 * leave Google Photos while a few hundred go over. Each share is one job; jobs run in order.
 */
public class SendService extends Service {
    static final String EXTRA_ALBUM_NAME = "albumName", EXTRA_ALBUM_KEY = "albumKey";
    private static final String CHANNEL = "send";
    private static final int ONGOING = 1;
    private static final long MAX_ORIGINAL = 80L * 1024 * 1024;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private int jobs;
    private NotificationManager nm;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Sending to the TV", NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = note("Getting ready to send to the TV…", 0, 0, true);
        if (Build.VERSION.SDK_INT >= 29) startForeground(ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(ONGOING, n);
        if (intent == null || intent.getClipData() == null) { finishJob(); return START_NOT_STICKY; }
        List<Uri> uris = new ArrayList<>();
        ClipData clip = intent.getClipData();
        for (int i = 0; i < clip.getItemCount(); i++) if (clip.getItemAt(i).getUri() != null) uris.add(clip.getItemAt(i).getUri());
        String name = intent.getStringExtra(EXTRA_ALBUM_NAME), key = intent.getStringExtra(EXTRA_ALBUM_KEY);
        synchronized (this) { jobs++; }
        worker.execute(() -> { try { send(uris, name, key); } finally { finishJob(); } });
        return START_NOT_STICKY;
    }

    private synchronized void finishJob() {
        if (jobs > 0) jobs--;
        if (jobs == 0) { stopForeground(STOP_FOREGROUND_DETACH); stopSelf(); }
    }

    private void send(List<Uri> uris, String albumName, String albumKey) {
        Tv tv = Tv.saved(this);
        if (tv == null) { done("Not connected to the TV", "Open the phone remote page and tap Connect this phone."); return; }
        int total = uris.size(), sent = 0, already = 0, failed = 0;
        String problem = null;
        File tmp = new File(getCacheDir(), "send.jpg");
        try {
            // What the TV has: names, and the taken second + shape of each (photos added with the picker).
            Set<String> names = new HashSet<>();
            Map<Long, List<Float>> byTime = new HashMap<>();
            for (String line : tv.get("/takeout/have", 120000).split("\n")) {
                String[] p = line.split("\t");
                if (p.length < 3) continue;
                names.add(p[0]);
                try {
                    long t = Long.parseLong(p[1]);
                    if (t >= 0) byTime.computeIfAbsent(t, x -> new ArrayList<>()).add(Float.parseFloat(p[2]));
                } catch (NumberFormatException ignored) { }
            }
            for (int i = 0; i < total; i++) {
                nm.notify(ONGOING, note("Sending to the TV: " + (i + 1) + " of " + total, i, total, true));
                try {
                    byte[] original;
                    try (InputStream in = getContentResolver().openInputStream(uris.get(i))) {
                        if (in == null) throw new IOException("can't open");
                        original = Tv.readAll(in);
                    }
                    if (original.length > MAX_ORIGINAL) throw new IOException("too big");
                    Shrink s = new Shrink(original);
                    boolean have = names.contains(s.name);
                    if (!have && s.takenSeconds() >= 0) {   // added with the picker before: same second, same shape
                        List<Float> shapes = byTime.get(s.takenSeconds());
                        if (shapes != null) for (float a : shapes) if (Math.abs(a - s.aspect) < 0.03f) { have = true; break; }
                        if (have) { already++; continue; }
                    }
                    JSONObject r = with3Tries(tv, s.name, have ? null : s.jpeg(tmp), albumName, albumKey);
                    if (r.optBoolean("ok")) {
                        if (have || r.optBoolean("already")) already++; else sent++;
                        names.add(s.name);
                    } else if (r.optBoolean("full")) {
                        problem = r.optString("error", "The TV is full.");
                        failed += total - i;
                        break;
                    } else {
                        failed++;
                        problem = r.optString("error", "");
                    }
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    Log.w("SendService", "photo " + i + ": " + e);
                    failed++;
                    if (e instanceof IOException && e.getMessage() != null && e.getMessage().contains("Connect")) { problem = e.getMessage(); failed += total - i - 1; break; }
                }
            }
            try { tv.get("/takeout/flush", 120000); } catch (IOException ignored) { }
        } catch (IOException e) {
            done("Can't reach the TV", "Is the TV on, and is this phone on the home Wi-Fi? " + (e.getMessage() == null ? "" : e.getMessage()));
            return;
        } finally { tmp.delete(); }

        StringBuilder b = new StringBuilder();
        if (already > 0) b.append(already).append(" were already on the TV. ");
        if (failed > 0) b.append(failed).append(" couldn't be sent. ");
        if (problem != null && !problem.isEmpty()) b.append(problem);
        done(sent + (sent == 1 ? " photo" : " photos") + " sent to the TV", b.toString().trim());
    }

    private static JSONObject with3Tries(Tv tv, String name, byte[] jpeg, String albumName, String albumKey) throws IOException {
        IOException last = null;
        for (int t = 0; t < 3; t++) {
            try { return tv.upload(name, jpeg, albumName, albumKey); }
            catch (IOException e) {
                last = e;
                if (e.getMessage() != null && e.getMessage().contains("Connect")) throw e;
                try { Thread.sleep(3000L * (t + 1)); } catch (InterruptedException ie) { throw e; }
            }
        }
        throw last;
    }

    private void done(String title, String text) {
        Notification.Builder b = new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true);
        nm.notify((int) (System.currentTimeMillis() & 0xffffff) + 2, b.build());
    }

    private Notification note(String title, int done, int total, boolean ongoing) {
        Notification.Builder b = new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(title).setOngoing(ongoing).setOnlyAlertOnce(true);
        if (total > 0) b.setProgress(total, done, false);
        return b.build();
    }
}
