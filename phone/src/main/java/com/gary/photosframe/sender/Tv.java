package com.gary.photosframe.sender;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * The TV's phone server (the TV app's CornerServer, port 8081) with its private key, saved when the owner taps
 * "Connect" on the phone remote page. Uses the same /takeout routes as the PC's Takeout loader.
 */
final class Tv {
    final String base, key;

    private Tv(String base, String key) { this.base = base; this.key = key; }

    static Tv saved(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String b = p.getString("tv", ""), k = p.getString("key", "");
        return b.isEmpty() || k.isEmpty() ? null : new Tv(b, k);
    }

    static void save(Context ctx, String base, String key) {
        prefs(ctx).edit().putString("tv", base).putString("key", key).apply();
    }

    /** The TV's albums as last seen ([{key, name, count, label}] JSON), so sharing works away from home. */
    static String cachedAlbums(Context ctx) { return prefs(ctx).getString("albums", "[]"); }

    static void refreshAlbums(Context ctx, Tv tv) {
        try { prefs(ctx).edit().putString("albums", tv.get("/takeout/albums", 8000)).apply(); } catch (IOException ignored) { }
    }

    private static SharedPreferences prefs(Context ctx) { return ctx.getSharedPreferences("tv", Context.MODE_PRIVATE); }

    String url(String path, String... params) {
        StringBuilder b = new StringBuilder(base).append(path).append("?k=").append(enc(key));
        for (int i = 0; i + 1 < params.length; i += 2)
            if (params[i + 1] != null && !params[i + 1].isEmpty()) b.append('&').append(params[i]).append('=').append(enc(params[i + 1]));
        return b.toString();
    }

    String get(String path, int timeoutMs) throws IOException { return call(url(path), null, timeoutMs); }

    /** Hands the TV a Google Photos album link; the TV reads the album and downloads it itself. */
    JSONObject albumLink(String link) throws IOException {
        try { return new JSONObject(call(url("/takeout/link", "url", link), null, 120000)); }
        catch (org.json.JSONException e) { throw new IOException("odd answer from the TV"); }
    }

    /** Sends one photo (body null: a photo the TV already has, just its album). Returns the TV's JSON answer. */
    JSONObject upload(String file, byte[] body, String albumName, String albumKey) throws IOException {
        try {
            return new JSONObject(call(url("/takeout/upload", "file", file, "name", albumName, "key", albumKey), body == null ? new byte[0] : body, 60000));
        } catch (org.json.JSONException e) { throw new IOException("odd answer from the TV"); }
    }

    private static String call(String u, byte[] body, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(timeoutMs);
        try {
            if (body != null) {
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(body.length);
                c.setRequestProperty("Content-Type", "image/jpeg");
                try (OutputStream out = c.getOutputStream()) { out.write(body); }
            }
            int code = c.getResponseCode();
            if (code == 403) throw new IOException("The TV didn't accept this phone. Tap Connect on the phone remote page again.");
            if (code != 200) throw new IOException("The TV answered " + code);
            try (InputStream in = c.getInputStream()) { return new String(readAll(in), StandardCharsets.UTF_8); }
        } finally { c.disconnect(); }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) b.write(buf, 0, n);
        return b.toByteArray();
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; }
    }
}
