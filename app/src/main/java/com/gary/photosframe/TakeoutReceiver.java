package com.gary.photosframe;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * The TV's side of the PC Takeout loader (asked 2026-12-02: "upload every photo I have", ~100,000). The PC
 * (tools/takeout_loader.py) unpacks Google Takeout zips, shrinks each photo to frame size with its date in
 * EXIF, and sends it here over the home Wi-Fi through the phone server (CornerServer, same private key).
 *
 * - have: what is already here, so the PC skips it (also photos from the phone's picker, matched by date).
 * - upload: one JPEG (or, for a photo already here, no body: just its album), named tk_<16 hex of the original's hash>.jpg, into a Google Photos album by name.
 *   The same photo sent again (it sits in a year folder AND an album folder) only joins the album.
 *   Never clears old trips to make room (unlike the picker): when "Space for photos" is reached it says full.
 * - forget: deletes one tk_ photo (tests, mistakes).
 * - flush: the PC finished a lot; the library reads the new photos' dates and fits them into the round.
 */
final class TakeoutReceiver {
    private TakeoutReceiver() { }

    static final long MAX_BYTES = 12L * 1024 * 1024;
    private static long used = -1;                                    // bytes of photos here, counted once
    private static int received;                                       // since the last flush
    private static final Map<String, String> albumIds = new HashMap<>();   // album name → id, until flush

    static synchronized String have(Context app) { return PhotoLibrary.get(app).haveList(); }

    /** The albums and named trips the phone app offers: [{key, name, count, label}], newest first. */
    static synchronized String albums(Context app) { return PhonePick.albumsJson(PhotoLibrary.get(app).namedChoices()); }

    /**
     * rawAlbum: an album by name (created if new). key: an existing album or named trip from albums() ("album:<id>" or
     * "start~end"; a trip becomes an album of the same name so photos from other dates can join it). key wins.
     */
    static synchronized String upload(Context app, String file, String rawAlbum, String key, InputStream in, long length) {
        try {
            PhotoLibrary library = PhotoLibrary.get(app);
            File dir = Storage.photoDir(app), dest = new File(dir, file);
            if (!file.matches("[A-Za-z0-9_-]{1,100}[.]jpg")) return error("bad name", false);
            boolean already = dest.exists();
            if (!already) {   // a new photo: only the loader's own names, with the photo as the body
                if (!file.matches("tk_[0-9a-f]{16}[.]jpg")) return error("not on the TV", false);
                if (length <= 0 || length > MAX_BYTES) return error("bad size", false);
                byte[] body = readFully(in, (int) length);
                if (body == null) return error("the photo arrived cut short", false);
                if (used < 0) used = library.photoBytes();
                long budget = new Settings(app).spaceBytes();
                if (used + body.length > budget || !Storage.hasRoomForOne(app))
                    return error("The TV's \"Space for photos\" is full (" + Storage.gb(used) + " of " + Storage.gb(budget)
                            + "). Raise it in Settings, or free room on the TV.", true);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(body, 0, body.length, o);
                if (o.outWidth <= 0 || o.outHeight <= 0) return error("not a photo", false);
                dir.mkdirs();
                File part = new File(dir, file + ".part");
                try (FileOutputStream out = new FileOutputStream(part)) { out.write(body); out.getFD().sync(); }
                if (!part.renameTo(dest)) { part.delete(); return error("can't save on the TV", false); }
                Turner.applyNote(dest);   // the phone app turns photos already; a Takeout file may still carry the note
                used += body.length;
                received++;
            }
            String album = PhonePick.clean(rawAlbum);
            key = key == null ? "" : key.trim();
            // A photo already in an album stays there: the owner's own albums (and the first Google album it
            // arrived with) win over a later copy in another album folder.
            if ((!album.isEmpty() || !key.isEmpty()) && !library.inAlbum(file)) {
                String cacheKey = key.isEmpty() ? "name:" + album : "key:" + key, id = albumIds.get(cacheKey);
                if (id == null) {
                    if (!key.isEmpty()) {
                        id = AlbumStore.albumId(key);
                        if (id == null) id = library.albumFromTrip(key);
                        if (id == null) return error("That album isn't on the TV any more.", false);
                    } else id = library.createAlbum(album);
                    albumIds.put(cacheKey, id);
                }
                library.addToAlbum(id, Collections.singletonList(file), false);
            }
            return new JSONObject().put("ok", true).put("already", already).toString();
        } catch (Exception e) {
            Log.w("Takeout", "upload " + file + ": " + e);
            return error("TV error: " + e.getMessage(), false);
        }
    }

    /** Takes back one photo the loader sent (tk_ names only; for tests and mistakes). Call flush after. */
    static synchronized String forget(Context app, String file) {
        if (!file.matches("tk_[0-9a-f]{16}[.]jpg")) return error("bad name", false);
        File f = new File(Storage.photoDir(app), file);
        boolean gone = f.delete();
        used = -1;
        return gone ? "{\"ok\":true}" : error("not on the TV", false);
    }

    /** The PC finished a lot: save albums, read the new photos' dates, fit them into the round. */
    static synchronized String flush(Context app) {
        PhotoLibrary library = PhotoLibrary.get(app);
        library.flushAlbums();
        long t0 = System.currentTimeMillis();
        library.refresh();
        Log.i("Takeout", "flush: " + received + " new photos, library refreshed in " + (System.currentTimeMillis() - t0) + " ms");
        received = 0;
        used = -1;
        albumIds.clear();
        try {
            return new JSONObject().put("ok", true).put("photos", Storage.photoCount(app)).put("free", Storage.free(app)).toString();
        } catch (Exception e) { return "{\"ok\":true}"; }
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(n);
        byte[] buf = new byte[65536];
        int left = n;
        while (left > 0) {
            int r = in.read(buf, 0, Math.min(buf.length, left));
            if (r < 0) return null;
            b.write(buf, 0, r);
            left -= r;
        }
        return b.toByteArray();
    }

    private static String error(String message, boolean full) {
        try { return new JSONObject().put("ok", false).put("full", full).put("error", message).toString(); }
        catch (Exception e) { return "{\"ok\":false}"; }
    }
}
