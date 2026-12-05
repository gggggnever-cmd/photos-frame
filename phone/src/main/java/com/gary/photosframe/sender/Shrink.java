package com.gary.photosframe.sender;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.util.TimeZone;

/**
 * One photo made ready for the TV, the same way as the PC's Takeout loader (tools/takeout_loader.py): upright,
 * fitting 1920x1440, JPEG quality 70 (~330 KB), the capture date kept in EXIF, named tk_<16 hex of the original's
 * SHA-1>.jpg so the same photo sent twice (from the phone or the PC) is recognised.
 */
final class Shrink {
    static final int MAX_W = 1920, MAX_H = 1440, QUALITY = 70;

    final String name;     // tk_....jpg
    final String taken;    // "yyyy:MM:dd HH:mm:ss" camera-local, or null
    final float aspect;    // width/height once upright
    private final byte[] original;
    private final int orientation;

    Shrink(byte[] original) throws IOException {
        this.original = original;
        name = "tk_" + sha1(original).substring(0, 16) + ".jpg";
        String t = null;
        int o = ExifInterface.ORIENTATION_NORMAL;
        try {
            ExifInterface ex = new ExifInterface(new ByteArrayInputStream(original));
            t = ex.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
            if (t == null) t = ex.getAttribute(ExifInterface.TAG_DATETIME);
            o = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Exception ignored) { }
        taken = t != null && t.length() >= 19 && !t.startsWith("0000") ? t.substring(0, 19) : null;
        orientation = o;
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(original, 0, original.length, b);
        if (b.outWidth <= 0 || b.outHeight <= 0) throw new IOException("not a photo");
        boolean turned = o == ExifInterface.ORIENTATION_ROTATE_90 || o == ExifInterface.ORIENTATION_ROTATE_270
                || o == ExifInterface.ORIENTATION_TRANSPOSE || o == ExifInterface.ORIENTATION_TRANSVERSE;
        aspect = turned ? (float) b.outHeight / b.outWidth : (float) b.outWidth / b.outHeight;
    }

    /** The TV's "taken" number: the camera's wall clock read as UTC (PhotoLibrary does the same), or -1. */
    long takenSeconds() {
        if (taken == null) return -1;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(taken).getTime() / 1000;
        } catch (Exception e) { return -1; }
    }

    /** The JPEG to send. tmp is a scratch file in the app's cache. */
    byte[] jpeg(File tmp) throws IOException {
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(original, 0, original.length, b);
        int sample = 1;
        while (b.outWidth / (sample * 2) >= MAX_W && b.outHeight / (sample * 2) >= MAX_H) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        Bitmap bmp = BitmapFactory.decodeByteArray(original, 0, original.length, d);
        if (bmp == null) throw new IOException("can't read this photo");

        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.postScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: m.postRotate(90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: m.postRotate(270); m.postScale(-1, 1); break;
            default: break;
        }
        int w = bmp.getWidth(), h = bmp.getHeight();
        boolean turned = orientation >= ExifInterface.ORIENTATION_TRANSPOSE;
        int uw = turned ? h : w, uh = turned ? w : h;   // upright size
        float scale = Math.min(1f, Math.min((float) MAX_W / uw, (float) MAX_H / uh));
        m.postScale(scale, scale);
        Bitmap out = Bitmap.createBitmap(bmp, 0, 0, w, h, m, true);
        if (out != bmp) bmp.recycle();

        try (FileOutputStream f = new FileOutputStream(tmp)) { out.compress(Bitmap.CompressFormat.JPEG, QUALITY, f); }
        out.recycle();
        if (taken != null) {
            ExifInterface ex = new ExifInterface(tmp.getAbsolutePath());
            ex.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, taken);
            ex.setAttribute(ExifInterface.TAG_DATETIME, taken);
            ex.saveAttributes();
        }
        return Files.readAllBytes(tmp.toPath());
    }

    private static String sha1(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(b);
            StringBuilder s = new StringBuilder();
            for (byte x : d) s.append(String.format("%02x", x));
            return s.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }
}
