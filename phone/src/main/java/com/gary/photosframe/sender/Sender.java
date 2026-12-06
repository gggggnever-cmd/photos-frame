package com.gary.photosframe.sender;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Empties the queue onto the TV while the TV answers (home Wi-Fi, TV on). Used by the background job (SendJob) and by
 * Send now (SendService). One run at a time. Only network work here: the photos were made TV-sized when shared.
 */
final class Sender {
    private Sender() { }

    interface Progress { void at(int done, int total); }

    static final class Result {
        int sent, already, failed, left;
        boolean reached;          // the TV answered at all
        boolean full;             // the TV's "Space for photos" is full
        String problem = "";
        boolean busy;             // another run was going
        final List<String> albums = new ArrayList<>();   // album links the TV took: "Spain 2024 (817 photos)"
    }

    private static final AtomicBoolean RUNNING = new AtomicBoolean();

    static Result drain(Context ctx, long deadlineMs, Progress progress) {
        Result r = new Result();
        if (!RUNNING.compareAndSet(false, true)) { r.busy = true; r.left = Queue.pending(ctx); return r; }
        try {
            run(ctx, deadlineMs, progress, r);
        } finally {
            RUNNING.set(false);
            r.left = Queue.pending(ctx);
        }
        return r;
    }

    private static void run(Context ctx, long deadlineMs, Progress progress, Result r) {
        Tv tv = Tv.saved(ctx);
        List<Queue.Item> items = Queue.items(ctx);
        List<String> links = Queue.links(ctx);
        if (tv == null || (items.isEmpty() && links.isEmpty())) return;
        Set<String> names = new HashSet<>();
        Map<Long, List<Float>> byTime = new HashMap<>();
        try {
            for (String line : tv.get("/takeout/have", 60000).split("\n")) {
                String[] p = line.split("\t");
                if (p.length < 3) continue;
                names.add(p[0]);
                try {
                    long t = Long.parseLong(p[1]);
                    if (t >= 0) byTime.computeIfAbsent(t, x -> new ArrayList<>()).add(Float.parseFloat(p[2]));
                } catch (NumberFormatException ignored) { }
            }
        } catch (IOException e) {
            Log.i("Sender", "TV not reachable: " + e.getMessage());
            r.problem = e.getMessage() == null ? "" : e.getMessage();
            return;
        }
        r.reached = true;
        Tv.refreshAlbums(ctx, tv);
        try {   // album links first: tiny, and the TV does the downloading
            for (String link : links) {
                JSONObject a = tv.albumLink(link);
                if (a.optBoolean("ok")) r.albums.add(a.optString("title", "An album") + " (" + a.optInt("photos") + " photos)");
                else { r.failed++; r.problem = a.optString("error", ""); }
                Queue.removeLink(ctx, link);   // a link the TV can't read won't get better by retrying
            }
        } catch (IOException e) {
            Log.i("Sender", "stopped at an album link: " + e.getMessage());
            return;
        }
        int i = 0;
        try {
            for (Queue.Item it : items) {
                if (System.currentTimeMillis() > deadlineMs) break;
                if (progress != null) progress.at(i, items.size());
                i++;
                boolean have = names.contains(it.name);
                if (!have && it.taken >= 0) {   // added with the TV's picker before: same second, same shape
                    List<Float> shapes = byTime.get(it.taken);
                    if (shapes != null) for (float a : shapes) if (Math.abs(a - it.aspect) < 0.03f) { have = true; break; }
                    if (have) { r.already++; Queue.remove(it); continue; }
                }
                byte[] body = have ? null : Files.readAllBytes(it.jpg.toPath());
                JSONObject a = tv.upload(it.name, body, it.albumName, it.albumKey);
                if (!a.optBoolean("ok") && !it.albumKey.isEmpty() && a.optString("error").contains("isn't on the TV")) {
                    // The album was removed since: make one of the same name instead.
                    a = tv.upload(it.name, body, it.albumLabel.isEmpty() ? "From the phone" : it.albumLabel, "");
                }
                if (a.optBoolean("ok")) {
                    if (have || a.optBoolean("already")) r.already++; else r.sent++;
                    names.add(it.name);
                    Queue.remove(it);
                } else if (a.optBoolean("full")) {
                    r.full = true;
                    r.problem = a.optString("error", "The TV is full.");
                    break;
                } else {
                    r.failed++;          // the TV refused this one (not a photo, too big): drop it
                    r.problem = a.optString("error", "");
                    Queue.remove(it);
                }
            }
        } catch (IOException e) {        // Wi-Fi dropped or the TV went to sleep: the rest waits for next time
            Log.i("Sender", "stopped: " + e.getMessage());
        }
        if (r.sent + r.already > 0) {
            try { tv.get("/takeout/flush", 120000); } catch (IOException ignored) { }
        }
    }
}
