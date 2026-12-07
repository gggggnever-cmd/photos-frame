package com.gary.photosframe;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.media.ExifInterface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Google Photos album links (asked 2026-12-06): the owner shares an album's link ("Share → Create link",
 * photos.app.goo.gl/…) to the phone app, which hands it to the TV; the TV downloads every photo into an album of
 * the same name. Copied once (asked 2026-12-06: "for now those albums don't get updated"); a failed or unfinished copy
 * (no internet, Space full) is tried again every hour. Sharing the same link again copies it again (only new photos
 * download). A "living" album that keeps updating is for a later version.
 *
 * Google has no official way to read these, so this reads the album's public web page the way a browser does:
 * the page carries the first 300 photos as JSON (block "ds:1"), and the rest come 300 at a time from the page's own
 * "load more" call (batchexecute, rpc snAcKc). Checked 2026-12-06 on an 817-photo album: all 817 arrived. If Google
 * changes the page this stops working (says so in the log) and nothing on the TV is harmed.
 *
 * Photos are saved like the others: at most 1920x1440 (Google resizes, "=w1920-h1440"), the capture date written
 * into EXIF (Google's time plus the camera's time zone, so it matches photos picked on the phone), named
 * gl_<16 hex of Google's photo id>.jpg. A photo already on the TV (same name, or same second and shape) is not
 * downloaded again. Videos are skipped. Like the Takeout loader it never clears old trips: it stops when "Space for
 * photos" is full. Removing a photo from the Google album does not remove it from the TV.
 */
final class AlbumLink {
    private AlbumLink() { }

    private static final String UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Safari/537.36";
    private static final Pattern SHARE = Pattern.compile("/share/([A-Za-z0-9_-]+)\\?key=([A-Za-z0-9_-]+)");
    private static final Pattern LINK = Pattern.compile("https://(photos[.]app[.]goo[.]gl/[A-Za-z0-9]+|photos[.]google[.]com/share/[A-Za-z0-9_-]+\\?key=[A-Za-z0-9_-]+)");

    private static final Object LOCK = new Object();
    private static Thread worker;
    private static boolean wake;

    /** One photo of an album. */
    static final class Item {
        final String id, url;
        final int w, h;
        final long taken;    // seconds since 1970 in the camera's local time (like PhotoLibrary's Meta)
        Item(String id, String url, int w, int h, long taken) { this.id = id; this.url = url; this.w = w; this.h = h; this.taken = taken; }
    }

    /** An album as read from its link. */
    static final class Listing {
        String title = "";
        int total;
        final List<Item> photos = new ArrayList<>();
        int videos;
    }

    /** The link in a shared text ("Check out my album… https://photos.app.goo.gl/…"), or null. */
    static String find(String text) {
        Matcher m = LINK.matcher(text == null ? "" : text);
        return m.find() ? m.group() : null;
    }

    /**
     * From the phone app: reads the album (to check the link and get its name), remembers it, starts the downloads.
     * Returns {"ok":true,"title":…,"photos":n} or {"ok":false,"error":…}.
     */
    static String add(Context ctx, String rawUrl) {
        Context app = ctx.getApplicationContext();
        String url = find(rawUrl);
        try {
            if (url == null) return error("That isn't a Google Photos album link.");
            Listing l = list(url);
            if (l.photos.isEmpty()) return error("That album has no photos the TV can show.");
            synchronized (LOCK) {
                JSONArray links = load(app);
                JSONObject found = null;
                for (int i = 0; i < links.length(); i++) if (links.getJSONObject(i).getString("url").equals(url)) found = links.getJSONObject(i);
                if (found == null) { found = new JSONObject().put("url", url).put("added", System.currentTimeMillis()); links.put(found); }
                found.put("title", l.title).put("checked", 0);
                save(app, links);
            }
            start(app);
            Log.i("AlbumLink", "added \"" + l.title + "\": " + l.photos.size() + " photos, " + l.videos + " videos skipped");
            return new JSONObject().put("ok", true).put("title", l.title).put("photos", l.photos.size()).toString();
        } catch (Exception e) {
            Log.w("AlbumLink", "add: " + e);
            return error("Couldn't read that album (" + e.getMessage() + "). Is the link still shared?");
        }
    }

    /** Starts the background worker once per process (from the frame and the phone server); wakes it if running. */
    static void start(Context ctx) {
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            wake = true;
            LOCK.notifyAll();
            if (worker != null) return;
            worker = new Thread(() -> loop(app), "album-links");
            worker.setPriority(Thread.MIN_PRIORITY);
            worker.setDaemon(true);
            worker.start();
        }
    }

    private static void loop(Context app) {
        while (true) {
            try {
                JSONArray links;
                synchronized (LOCK) { wake = false; links = load(app); }
                for (int i = 0; i < links.length(); i++) {
                    JSONObject o = links.getJSONObject(i);
                    if (o.optLong("checked") > 0) continue;   // copied already
                    boolean done = sync(app, o.getString("url"));
                    if (done) synchronized (LOCK) {   // the list may have changed meanwhile: update by url
                        JSONArray now = load(app);
                        for (int j = 0; j < now.length(); j++)
                            if (now.getJSONObject(j).getString("url").equals(o.getString("url"))) now.getJSONObject(j).put("checked", System.currentTimeMillis());
                        save(app, now);
                    }
                }
                synchronized (LOCK) { if (!wake) LOCK.wait(60L * 60 * 1000); }   // look again in an hour (or when woken)
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                Log.w("AlbumLink", "loop: " + e);
                try { Thread.sleep(10 * 60 * 1000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    /** Downloads what is new in one album link. True when it got through the album (or the link is gone for good). */
    private static boolean sync(Context app, String url) {
        Listing l;
        try { l = list(url); } catch (Exception e) { Log.w("AlbumLink", "can't read " + url + ": " + e); return false; }
        PhotoLibrary library = PhotoLibrary.get(app);
        File dir = Storage.photoDir(app);
        dir.mkdirs();
        // What is here: by name, and by (taken second → aspects) for photos that came another way (phone picker, Takeout).
        Map<Long, List<Object[]>> byTaken = new HashMap<>();
        Set<String> names = new HashSet<>();
        for (String line : library.haveList().split("\n")) {
            String[] p = line.split("\t");
            if (p.length < 3) continue;
            names.add(p[0]);
            try {
                long t = Long.parseLong(p[1]);
                if (t >= 0) byTaken.computeIfAbsent(t, k -> new ArrayList<>()).add(new Object[]{p[0], Float.parseFloat(p[2])});
            } catch (NumberFormatException ignored) { }
        }
        String albumId = library.createAlbum(l.title.isEmpty() ? "Shared album" : l.title);
        long used = library.photoBytes(), budget = new Settings(app).spaceBytes();
        int added = 0, joined = 0, failed = 0, sinceRefresh = 0;
        boolean full = false;
        List<String> join = new ArrayList<>();
        for (Item it : l.photos) {
            String file = "gl_" + hex16(it.id) + ".jpg";
            String have = names.contains(file) ? file : match(byTaken, it);
            if (have != null) { if (!library.inAlbum(have)) join.add(have); continue; }
            if (used >= budget || !Storage.hasRoomForOne(app)) { full = true; break; }
            try {
                long n = download(it, new File(dir, file));
                used += n;
                names.add(file);
                if (!library.inAlbum(file)) join.add(file);
                added++;
                sinceRefresh++;
            } catch (Exception e) {
                failed++;
                Log.w("AlbumLink", "photo " + it.id + ": " + e);
            }
            if (sinceRefresh >= 50) {   // show the new photos as they come, not only at the end
                library.addToAlbum(albumId, join, true);
                joined += join.size();
                join.clear();
                library.refresh();
                sinceRefresh = 0;
            }
            try { Thread.sleep(150); } catch (InterruptedException e) { break; }   // gentle on Google and the TV
        }
        if (!join.isEmpty()) { library.addToAlbum(albumId, join, true); joined += join.size(); }
        library.flushAlbums();
        if (added > 0 || joined > 0) library.refresh();
        Log.i("AlbumLink", "\"" + l.title + "\": " + added + " downloaded, " + joined + " put in the album, " + failed + " failed, "
                + l.videos + " videos skipped" + (full ? ", stopped: space for photos is full" : ""));
        if (added > 0) toast(app, String.format(Locale.US, "%,d", added) + (added == 1 ? " photo" : " photos") + " from "
                + l.title + (added == 1 ? " is" : " are") + " on the TV");
        if (full) toast(app, "The TV's \"Space for photos\" is full. Raise it in Settings to get the rest of " + l.title + ".");
        return !full && failed == 0;
    }

    /** The photo here with the same capture second and shape (the camera's clock, so either way of adding agrees). */
    private static String match(Map<Long, List<Object[]>> byTaken, Item it) {
        List<Object[]> same = byTaken.get(it.taken);
        if (same == null || it.h <= 0) return null;
        float aspect = (float) it.w / it.h;
        for (Object[] o : same) if (Math.abs((Float) o[1] - aspect) <= 0.03f) return (String) o[0];
        return null;
    }

    private static long download(Item it, File dest) throws IOException {
        // "-rj" asks Google for a JPEG even when the original is a PNG or similar (4 of 816 in the first album weren't).
        HttpURLConnection c = open(it.url + "=w" + Shrinker.MAX_W + "-h" + Shrinker.MAX_H + "-rj");
        byte[] body;
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            body = readAll(c.getInputStream(), TakeoutReceiver.MAX_BYTES);
        } finally { c.disconnect(); }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(body, 0, body.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) throw new IOException("not a picture");
        if (!"image/jpeg".equals(o.outMimeType)) {   // still not a JPEG: make it one here (EXIF needs JPEG)
            android.graphics.Bitmap b = BitmapFactory.decodeByteArray(body, 0, body.length);
            if (b == null) throw new IOException("can't read " + o.outMimeType);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, jpeg);
            b.recycle();
            body = jpeg.toByteArray();
        }
        File part = new File(dest.getParentFile(), dest.getName() + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) { out.write(body); out.getFD().sync(); }
        SimpleDateFormat f = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));   // taken is already the camera's local time
        ExifInterface exif = new ExifInterface(part.getAbsolutePath());
        String when = f.format(new Date(it.taken * 1000));
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, when);
        exif.setAttribute(ExifInterface.TAG_DATETIME, when);
        exif.saveAttributes();
        if (!part.renameTo(dest)) { part.delete(); throw new IOException("can't save"); }
        Turner.applyNote(dest);   // in case Google kept a camera's "turn me" note
        return dest.length();
    }

    /** Reads the whole album: the page's first photos, then "load more" until the end. */
    static Listing list(String url) throws Exception {
        HttpURLConnection c = open(url);
        String page, finalUrl;
        try {
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            page = new String(readAll(c.getInputStream(), 40L * 1024 * 1024), StandardCharsets.UTF_8);
            finalUrl = c.getURL().toString();
        } finally { c.disconnect(); }
        Matcher m = SHARE.matcher(finalUrl);
        if (!m.find()) throw new IOException("not an album page");
        String albumId = m.group(1), key = m.group(2);
        int i = page.indexOf("key: 'ds:1'");
        int d = i < 0 ? -1 : page.indexOf("data:", i), e = d < 0 ? -1 : page.indexOf(", sideChannel", d);
        if (e < 0) throw new IOException("Google changed the album page");
        JSONArray data = new JSONArray(page.substring(d + 5, e));
        Listing l = new Listing();
        JSONArray head = data.optJSONArray(3);
        if (head != null) { l.title = head.optString(1, ""); l.total = head.optInt(21); }
        add(l, data.optJSONArray(1));
        String token = data.optString(2, null);
        for (int pages = 0; token != null && !token.isEmpty() && !"null".equals(token) && pages < 200; pages++) {
            JSONArray more = loadMore(albumId, key, token);
            add(l, more.optJSONArray(1));
            token = more.isNull(2) ? null : more.optString(2, null);
        }
        Log.i("AlbumLink", "\"" + l.title + "\": " + l.photos.size() + " photos, " + l.videos + " videos (album says " + l.total + ")");
        return l;
    }

    private static void add(Listing l, JSONArray items) {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONArray it = items.optJSONArray(i);
            if (it == null) continue;
            JSONArray img = it.optJSONArray(1);
            if (img == null) continue;
            boolean video = false;
            for (int j = 0; j < it.length(); j++) {
                JSONObject x = it.optJSONObject(j);
                if (x != null && x.has("76647426")) video = true;
            }
            if (video) { l.videos++; continue; }
            long utcMs = it.optLong(2), offsetMs = it.optLong(4);
            if (utcMs <= 0) continue;
            l.photos.add(new Item(it.optString(0), img.optString(0), img.optInt(1), img.optInt(2), (utcMs + offsetMs) / 1000));
        }
    }

    private static JSONArray loadMore(String albumId, String key, String token) throws Exception {
        String req = new JSONArray().put(new JSONArray().put(new JSONArray().put("snAcKc")
                .put(new JSONArray().put(albumId).put(token).put(JSONObject.NULL).put(key).toString())
                .put(JSONObject.NULL).put("generic"))).toString();
        byte[] body = ("f.req=" + URLEncoder.encode(req, "UTF-8")).getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = open("https://photos.google.com/_/PhotosUi/data/batchexecute");
        try {
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8");
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream o = c.getOutputStream()) { o.write(body); }
            if (c.getResponseCode() != 200) throw new IOException("load more: HTTP " + c.getResponseCode());
            String r = new String(readAll(c.getInputStream(), 40L * 1024 * 1024), StandardCharsets.UTF_8);
            for (String line : r.split("\n"))
                if (line.startsWith("[[\"wrb.fr\"")) return new JSONArray(new JSONArray(line).getJSONArray(0).getString(2));
            throw new IOException("Google changed the load-more answer");
        } finally { c.disconnect(); }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Accept-Language", "en");
        return c;
    }

    private static byte[] readAll(InputStream in, long max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(1 << 16);
        byte[] buf = new byte[65536];
        int r;
        while ((r = in.read(buf)) > 0) {
            b.write(buf, 0, r);
            if (b.size() > max) throw new IOException("too big");
        }
        return b.toByteArray();
    }

    private static String hex16(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < 8; i++) b.append(String.format("%02x", h[i]));
            return b.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    private static File file(Context app) { return new File(new File(app.getFilesDir(), "library"), "album_links.json"); }

    private static JSONArray load(Context app) {
        try {
            File f = file(app);
            if (!f.exists()) return new JSONArray();
            byte[] b = new byte[(int) f.length()];
            try (InputStream in = new java.io.FileInputStream(f)) { int n = 0; while (n < b.length) { int r = in.read(b, n, b.length - n); if (r < 0) break; n += r; } }
            return new JSONArray(new String(b, StandardCharsets.UTF_8));
        } catch (Exception e) { return new JSONArray(); }
    }

    private static void save(Context app, JSONArray links) {
        File f = file(app), tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(links.toString().getBytes(StandardCharsets.UTF_8)); }
        catch (IOException e) { Log.w("AlbumLink", "save: " + e); return; }
        if (!tmp.renameTo(f)) tmp.delete();
    }

    private static void toast(Context app, String text) {
        new Handler(Looper.getMainLooper()).post(() -> android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_LONG).show());
    }

    private static String error(String message) {
        try { return new JSONObject().put("ok", false).put("error", message).toString(); }
        catch (Exception e) { return "{\"ok\":false}"; }
    }
}
