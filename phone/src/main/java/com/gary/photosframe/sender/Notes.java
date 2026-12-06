package com.gary.photosframe.sender;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/** The app's notifications: progress while working, and one line when photos reach the TV (or can't). */
final class Notes {
    private Notes() { }

    static final String CHANNEL = "send";
    static final int ONGOING = 1, RESULT = 2;

    static NotificationManager nm(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Photos for the TV", NotificationManager.IMPORTANCE_LOW));
        return nm;
    }

    static Notification progress(Context ctx, String title, int done, int total) {
        Notification.Builder b = new Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(title).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open(ctx));
        if (total > 0) b.setProgress(total, done, false);
        return b.build();
    }

    static void show(Context ctx, String title, String text) {
        Notification.Builder b = new Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title).setAutoCancel(true).setContentIntent(open(ctx));
        if (text != null && !text.isEmpty()) b.setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text));
        nm(ctx).notify(RESULT, b.build());
    }

    /** After a send: says what arrived; silent when the TV simply wasn't reachable (the usual case away from home). */
    static void result(Context ctx, Sender.Result r) {
        if (r.busy || (!r.reached && r.sent == 0)) return;
        if (!r.albums.isEmpty()) {
            show(ctx, r.albums.size() == 1 ? "The TV is getting an album" : "The TV is getting " + r.albums.size() + " albums",
                    String.join(", ", r.albums) + ". It downloads them by itself and adds new photos later.");
            if (r.sent == 0 && r.failed == 0) return;
        }
        if (r.sent == 0 && r.already == 0 && r.failed == 0 && !r.full) return;   // nothing happened: the rest waits quietly
        StringBuilder t = new StringBuilder();
        if (r.already > 0) t.append(r.already).append(r.already == 1 ? " was" : " were").append(" already there. ");
        if (r.failed > 0) t.append(r.failed).append(" couldn't be added. ");
        if (r.left > 0) t.append(r.left).append(" still waiting. ");
        if (!r.problem.isEmpty() && (r.full || r.failed > 0)) t.append(r.problem);
        if (r.sent == 0 && t.length() == 0) return;
        show(ctx, r.sent + (r.sent == 1 ? " photo" : " photos") + " added to the TV", t.toString().trim());
    }

    private static PendingIntent open(Context ctx) {
        Intent i = new Intent(ctx, SendActivity.class).setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
