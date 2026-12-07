package com.gary.photosframe;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.os.SystemClock;
import android.util.Log;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sideways photos (asked 2026-12-06). Many cameras save a photo sideways plus an EXIF note "turn me"; the TV's
 * copies used to drop that note (BitmapFactory ignores it, and the old Shrinker didn't copy it), so those photos
 * showed sideways. Three fixes, all of which turn the JPEG itself (so every part of the app sees it upright):
 * 1. A photo that still has the note is turned by it (certain). Done for every file the sweep meets.
 * 2. Settings → Photos on the TV → Sideways photos starts the sweep: a photo with no note is tested with the face
 *    finder as it is, turned right and turned left; when faces appear only one way, it is turned that way.
 *    Photos with no faces (scenery) are left as they are. After the first sweep, new photos are checked too.
 * 3. The photo menu's "Turn photo" turns one by hand (and the sweep never touches it again).
 * Results in files/library/turned.tsv: name, degrees turned (0 = checked, left as is), how ("note", "faces",
 * "hand", "-"). Runs on the photo checker's low-priority thread, just before it.
 */
final class Turner {
    private Turner() { }

    private static final int LONG_SIDE = 960;        // the face test uses a ~960 px copy, like the photo checker
    private static final float MIN_FACE = 0.04f;     // a face must be at least 4% of the long side to count
    private static final AtomicBoolean RUNNING = new AtomicBoolean();
    private static volatile int checked, total, turnedNow;

    // ---- Turning a file ----

    /** Turns a photo file clockwise by 90, 180 or 270 degrees, keeping its dates. True when done. */
    static boolean turn(File f, int degrees) {
        degrees = ((degrees % 360) + 360) % 360;
        if (degrees == 0) return false;
        try {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b == null) return false;
            Matrix m = new Matrix();
            m.postRotate(degrees);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            return save(f, r);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            Log.w("Turner", "couldn't turn " + f.getName() + ": " + e);
            return false;
        }
    }

    /** If the file still carries the camera's "turn me" note, turns it by that note. Returns the degrees (0 if none). */
    static int applyNote(File f) {
        int deg = noteDegrees(f);
        if (deg == 0) return 0;
        return turn(f, deg) ? deg : 0;
    }

    private static int noteDegrees(File f) {
        try {
            int o = new ExifInterface(f.getAbsolutePath()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90 || o == ExifInterface.ORIENTATION_TRANSPOSE) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270 || o == ExifInterface.ORIENTATION_TRANSVERSE) return 270;
        } catch (IOException | RuntimeException ignored) { }
        return 0;
    }

    /** Writes the turned picture over the file (atomically), with the capture date and no "turn me" note. */
    private static boolean save(File f, Bitmap b) throws IOException {
        File tmp = new File(f.getParentFile(), f.getName() + ".turn");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            b.compress(Bitmap.CompressFormat.JPEG, 92, out);
        } finally {
            b.recycle();
        }
        ExifInterface src = new ExifInterface(f.getAbsolutePath()), dst = new ExifInterface(tmp.getAbsolutePath());
        boolean any = false;
        for (String tag : new String[]{ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_DIGITIZED}) {
            String v = src.getAttribute(tag);
            if (v != null) { dst.setAttribute(tag, v); any = true; }
        }
        if (any) dst.saveAttributes();
        String want = src.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
        if (want != null && !want.equals(new ExifInterface(tmp.getAbsolutePath()).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))) {
            tmp.delete();   // never lose a photo's date: trips depend on it
            return false;
        }
        long modified = f.lastModified();
        if (!tmp.renameTo(f)) { tmp.delete(); return false; }
        f.setLastModified(modified);   // keeps its place in the round
        return true;
    }

    // ---- The sweep ----

    /** Settings: starts checking every photo (and, from then on, new ones). */
    static void startSweep(Context ctx) {
        try { marker(ctx).createNewFile(); } catch (IOException ignored) { }
        kick(ctx);
    }

    /** Checks photos not checked yet: runs on the photo checker's thread (PhotoChecker.kick), never beside it. */
    static void kick(Context ctx) { PhotoChecker.kick(ctx); }

    /** From the photo checker's thread, before its own work: the sweep, once the owner has started it. */
    static void runIfStarted(Context ctx) {
        if (!marker(ctx).exists()) return;
        RUNNING.set(true);
        try {
            run(ctx);
        } catch (Throwable e) {
            Log.w("Turner", "stopped: " + e);
        } finally {
            RUNNING.set(false);
        }
    }

    /** For Settings: {checked, total, turned in all, running 0/1, started 0/1}. */
    static int[] progress(Context ctx) {
        int turned = 0;
        synchronized (Turner.class) { for (String[] r : load(ctx).values()) if (!"0".equals(r[0]) && !"hand".equals(r[1])) turned++; }
        return new int[]{checked, total, turned, RUNNING.get() ? 1 : 0, marker(ctx).exists() ? 1 : 0};
    }

    /** The photo menu turned one by hand: the sweep leaves it alone from now on. */
    static synchronized void handTurned(Context ctx, String name, int degrees) {
        Map<String, String[]> done = load(ctx);
        String[] was = done.get(name);
        int total = (was == null ? 0 : parse(was[0])) + degrees;
        done.put(name, new String[]{String.valueOf(((total % 360) + 360) % 360), "hand"});
        write(ctx, done);
    }

    private static void run(Context ctx) {
        PhotoLibrary lib = PhotoLibrary.get(ctx);
        List<File> todo = new ArrayList<>();
        File[] files = Storage.photoDir(ctx).listFiles((d, n) -> n.endsWith(".jpg"));
        synchronized (Turner.class) {
            Map<String, String[]> done = load(ctx);
            if (files != null) for (File f : files) if (!done.containsKey(f.getName())) todo.add(f);
        }
        if (todo.isEmpty()) return;
        // Oldest first (the owner, 2026-12-06): old cameras are the ones that left photos sideways.
        Map<String, Long> when = new HashMap<>();
        for (File f : todo) { long t = lib.takenOfFile(f.getName()); when.put(f.getName(), t < 0 ? Long.MAX_VALUE : t); }
        todo.sort((a, b) -> Long.compare(when.get(a.getName()), when.get(b.getName())));
        total = (files == null ? 0 : files.length);
        checked = total - todo.size();
        turnedNow = 0;
        long t0 = SystemClock.uptimeMillis();
        Log.i("Turner", "checking " + todo.size() + " photos for sideways ones");
        FaceDetector faces;
        try {
            faces = FaceDetection.getClient(new FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                    .setMinFaceSize(MIN_FACE)
                    .build());
        } catch (Throwable e) {
            Log.w("Turner", "face finder unavailable, only the cameras' notes are used: " + e);
            faces = null;
        }
        List<String> changed = new ArrayList<>();
        int sinceSave = 0;
        for (File f : todo) {
            synchronized (Turner.class) { if (load(ctx).containsKey(f.getName())) { checked++; continue; } }   // turned by hand meanwhile
            if (!f.exists()) { checked++; continue; }   // deleted meanwhile
            String how = "-";
            int deg = 0;
            try {
                deg = applyNote(f);
                if (deg != 0) how = "note";
                else if (faces != null) {
                    deg = guess(f, faces);
                    if (deg != 0) { if (turn(f, deg)) how = "faces"; else deg = 0; }
                }
            } catch (Throwable e) {
                Log.w("Turner", "skipped " + f.getName() + ": " + e);
            }
            synchronized (Turner.class) {
                Map<String, String[]> done = load(ctx);
                if (!done.containsKey(f.getName())) done.put(f.getName(), new String[]{String.valueOf(deg), how});
                if (++sinceSave >= 25 || deg != 0) { write(ctx, done); sinceSave = 0; }
            }
            checked++;
            if (deg != 0) {
                turnedNow++;
                changed.add(f.getName());
                Log.i("Turner", "turned " + f.getName() + " " + deg + "° (" + how + ")");
                if (changed.size() >= 10) { lib.turned(changed); changed.clear(); }
            }
            if (checked % 500 == 0) Log.i("Turner", checked + " of " + total + " checked, " + turnedNow + " turned");
            SystemClock.sleep(30);
        }
        synchronized (Turner.class) { write(ctx, load(ctx)); }
        if (!changed.isEmpty()) lib.turned(changed);
        if (faces != null) faces.close();
        Log.i("Turner", "done: " + todo.size() + " photos in " + (SystemClock.uptimeMillis() - t0) / 1000 + " s, " + turnedNow + " turned");
        // Turned photos lost their people/places result (lib.turned), so the checker, which runs next, redoes them.
    }

    /**
     * 0 when the photo looks upright (or can't tell), else 90 or 270: the turn that makes faces appear.
     * Faces as it is win at once; otherwise it must find faces one way and none the other.
     */
    static int guess(File f, FaceDetector detector) throws Exception {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int w = o.outWidth, h = o.outHeight;
        if (w <= 0 || h <= 0) return 0;
        int sample = 1;
        while (Math.max(w, h) / (sample * 2) >= LONG_SIDE) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        if (b == null) return 0;
        try {
            if (upright(b, 0, detector) > 0) return 0;
            int right = upright(b, 90, detector), left = upright(b, 270, detector);
            if (right > 0 && left == 0) return 90;
            if (left > 0 && right == 0) return 270;
            return 0;
        } finally {
            b.recycle();
        }
    }

    /** How many clear, upright faces the photo has once turned clockwise by deg. */
    private static int upright(Bitmap b, int deg, FaceDetector detector) throws Exception {
        Bitmap t = b;
        if (deg != 0) {
            Matrix m = new Matrix();
            m.postRotate(deg);
            t = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        }
        try {
            int n = 0, longSide = Math.max(t.getWidth(), t.getHeight());
            for (Face face : Tasks.await(detector.process(InputImage.fromBitmap(t, 0)))) {
                float size = (float) face.getBoundingBox().height() / longSide;
                if (size >= MIN_FACE && Math.abs(face.getHeadEulerAngleZ()) < 35) n++;   // roughly level
            }
            return n;
        } finally {
            if (t != b) t.recycle();
        }
    }

    // ---- turned.tsv ----

    private static File marker(Context ctx) { return new File(new File(ctx.getFilesDir(), "library"), "turn.started"); }
    private static File file(Context ctx) { return new File(new File(ctx.getFilesDir(), "library"), "turned.tsv"); }

    private static Map<String, String[]> cache;

    /** The results, read from turned.tsv once and then kept in memory (callers hold the class lock to change it). */
    private static synchronized Map<String, String[]> load(Context ctx) {
        if (cache != null) return cache;
        Map<String, String[]> out = cache = new HashMap<>();
        File f = file(ctx);
        if (!f.exists()) return out;
        try {
            for (String line : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n")) {
                String[] p = line.split("\t");
                if (p.length >= 3) out.put(p[0], new String[]{p[1], p[2]});
            }
        } catch (IOException ignored) { }
        return out;
    }

    private static synchronized void write(Context ctx, Map<String, String[]> done) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String[]> e : done.entrySet())
            sb.append(e.getKey()).append('\t').append(e.getValue()[0]).append('\t').append(e.getValue()[1]).append('\n');
        File f = file(ctx), tmp = new File(f.getPath() + ".tmp");
        try {
            f.getParentFile().mkdirs();
            Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
        } catch (IOException ignored) { }
    }

    /** Removes deleted photos from the list (after deleting an album). */
    static synchronized void forget(Context ctx, java.util.Collection<String> names) {
        Map<String, String[]> done = load(ctx);
        boolean any = false;
        for (String n : names) any |= done.remove(n) != null;
        if (any) write(ctx, done);
    }

    private static int parse(String s) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; } }
}
