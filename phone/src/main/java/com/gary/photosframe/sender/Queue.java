package com.gary.photosframe.sender;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Photos shared to the app and not on the TV yet (asked 2026-12-05: "share whenever I want; the TV gets them once
 * I'm home"). Google Photos only lets the app read a shared photo for a short time, so the TV-sized JPEG is made at
 * once and kept here (files/queue): <tk name>.jpg plus <tk name>.meta, which is written last and marks it complete.
 * meta lines: album name (new album) · album key (existing album or trip) · album label (its name, for when the
 * album is gone) · taken seconds · aspect · time added (ms).
 */
final class Queue {
    private Queue() { }

    static final class Item {
        final String name, albumName, albumKey, albumLabel;
        final long taken, added;
        final float aspect;
        final File jpg, meta;
        Item(File meta, String[] l) {
            this.meta = meta;
            name = meta.getName().substring(0, meta.getName().length() - 5);
            jpg = new File(meta.getParentFile(), name + ".jpg");
            albumName = at(l, 0); albumKey = at(l, 1); albumLabel = at(l, 2);
            taken = num(at(l, 3), -1); aspect = (float) dbl(at(l, 4)); added = num(at(l, 5), 0);
        }
    }

    static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "queue");
        d.mkdirs();
        return d;
    }

    static synchronized boolean has(Context ctx, String name) { return new File(dir(ctx), name + ".meta").exists(); }

    static synchronized void add(Context ctx, Shrink s, byte[] jpeg, String albumName, String albumKey, String albumLabel) throws IOException {
        File d = dir(ctx), jpg = new File(d, s.name + ".jpg"), part = new File(d, s.name + ".jpg.part");
        try (FileOutputStream out = new FileOutputStream(part)) { out.write(jpeg); }
        if (!part.renameTo(jpg)) { part.delete(); throw new IOException("can't save"); }
        String meta = clean(albumName) + "\n" + clean(albumKey) + "\n" + clean(albumLabel) + "\n" + s.takenSeconds() + "\n"
                + s.aspect + "\n" + System.currentTimeMillis() + "\n";
        File tmp = new File(d, s.name + ".meta.tmp");
        Files.write(tmp.toPath(), meta.getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(new File(d, s.name + ".meta"))) { tmp.delete(); throw new IOException("can't save"); }
    }

    /** Complete items, oldest first. */
    static synchronized List<Item> items(Context ctx) {
        File[] metas = dir(ctx).listFiles((x, n) -> n.endsWith(".meta"));
        List<Item> out = new ArrayList<>();
        if (metas == null) return out;
        for (File m : metas) {
            try {
                Item it = new Item(m, new String(Files.readAllBytes(m.toPath()), StandardCharsets.UTF_8).split("\n", -1));
                if (it.jpg.exists()) out.add(it); else m.delete();
            } catch (IOException ignored) { }
        }
        out.sort((a, b) -> Long.compare(a.added, b.added));
        return out;
    }

    static synchronized int count(Context ctx) {
        String[] n = dir(ctx).list((x, name) -> name.endsWith(".meta"));
        return n == null ? 0 : n.length;
    }

    static synchronized void remove(Item it) { it.meta.delete(); it.jpg.delete(); }

    /** Album links waiting for the TV (shared from Google Photos: Share → Create link), oldest first. */
    static synchronized List<String> links(Context ctx) {
        List<String> out = new ArrayList<>();
        for (String l : linkPrefs(ctx).getString("links", "").split("\n")) if (!l.trim().isEmpty()) out.add(l.trim());
        return out;
    }

    static synchronized void addLink(Context ctx, String url) {
        List<String> l = links(ctx);
        if (!l.contains(url)) { l.add(url); linkPrefs(ctx).edit().putString("links", String.join("\n", l)).commit(); }
    }

    static synchronized void removeLink(Context ctx, String url) {
        List<String> l = links(ctx);
        l.remove(url);
        linkPrefs(ctx).edit().putString("links", String.join("\n", l)).remove("t:" + url).commit();
    }

    /** The album's name as Google shows it ("Spain 2024"), or "" until it has been read. */
    static synchronized String title(Context ctx, String url) { return linkPrefs(ctx).getString("t:" + url, ""); }

    static synchronized void setTitle(Context ctx, String url, String title) {
        if (links(ctx).contains(url) && title != null && !title.isEmpty()) linkPrefs(ctx).edit().putString("t:" + url, title).commit();
    }

    /** Photos and album links still to go. */
    static synchronized int pending(Context ctx) { return count(ctx) + links(ctx).size(); }

    private static android.content.SharedPreferences linkPrefs(Context ctx) { return ctx.getSharedPreferences("links", Context.MODE_PRIVATE); }

    /** Bytes kept on the phone. */
    static synchronized long bytes(Context ctx) {
        File[] f = dir(ctx).listFiles();
        long sum = 0;
        if (f != null) for (File x : f) sum += x.length();
        return sum;
    }

    private static String clean(String s) { return s == null ? "" : s.replace('\n', ' ').trim(); }
    private static String at(String[] l, int i) { return i < l.length ? l[i] : ""; }
    private static long num(String s, long d) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return d; } }
    private static double dbl(String s) { try { return Double.parseDouble(s.trim()); } catch (Exception e) { return 0; } }
}
