package com.gary.photosframe.sender;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Shown when the owner shares photos to "Photos Frame TV" (Google Photos → Share): where should they go? Then the
 * SendService sends them. Also takes the phone remote page's Connect link, and explains itself when opened alone.
 */
public class SendActivity extends Activity {
    private static final int GOLD = 0xFFE6C08A, INK = 0xFFF1EDE4, SOFT = 0xFFA69D90, CARD = 0xFF292522;

    private LinearLayout box;
    private RadioGroup where;
    private EditText newName;
    private final List<String> keys = new ArrayList<>(), labels = new ArrayList<>();   // per radio id - 100: album key, name
    private final List<Uri> uris = new ArrayList<>();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(22);
        box.setPadding(p, p, p, dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(22));
        ScrollView sv = new ScrollView(this);
        sv.setBackground(bg);
        sv.addView(box);
        setContentView(sv);
        getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels - dp(24), dp(420)),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);

        Intent in = getIntent();
        String action = in.getAction();
        if (Intent.ACTION_VIEW.equals(action) && in.getData() != null) { connect(in.getData()); return; }
        if (Intent.ACTION_SEND.equals(action) && in.getParcelableExtra(Intent.EXTRA_STREAM) == null) { link(in.getStringExtra(Intent.EXTRA_TEXT)); return; }
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (uris.isEmpty()) { about(); return; }
        if (Tv.saved(this) == null) {
            message("Connect this phone first", "At home, on the TV press ▲ and choose YouTube corner. Scan the code with this phone, "
                    + "then on the page that opens tap “Connect this phone” under Send photos. Then share again.");
            return;
        }
        chooser();
    }

    /** A shared Google Photos album link (Share → Create link): kept, and the TV fetches the whole album when home. */
    private void link(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "https://(photos[.]app[.]goo[.]gl/[A-Za-z0-9]+|photos[.]google[.]com/share/[A-Za-z0-9_-]+[?]key=[A-Za-z0-9_-]+)").matcher(text == null ? "" : text);
        if (!m.find()) { message("That isn't an album link", "In Google Photos open an album, tap Share, then Create link (or Copy link), and share that to Photos Frame TV."); return; }
        if (Tv.saved(this) == null) {
            message("Connect this phone first", "At home, on the TV press ▲ and choose YouTube corner. Scan the code with this phone, "
                    + "then on the page that opens tap “Connect this phone” under Send photos. Then share again.");
            return;
        }
        Queue.addLink(this, m.group());
        SendJob.schedule(this);
        startForegroundService(new Intent(this, SendService.class).setAction(SendService.SEND_NOW));
        android.widget.Toast.makeText(this, "Album added. The TV downloads it when you're home, and later adds new photos from it.", android.widget.Toast.LENGTH_LONG).show();
        finish();
    }

    /** photosframe://connect?tv=http://192.168.0.x:8081&k=KEY */
    private void connect(Uri u) {
        String tv = u.getQueryParameter("tv"), k = u.getQueryParameter("k");
        if (tv == null || k == null || !tv.startsWith("http://")) { message("That link didn't work", "Open the phone remote page again and tap Connect."); return; }
        Tv.save(this, tv, k);
        new Thread(() -> Tv.refreshAlbums(this, Tv.saved(this))).start();   // so the album list works away from home
        if (Queue.pending(this) > 0) SendJob.schedule(this);
        message("Connected to the TV ✔", "Now in Google Photos select photos, tap Share and choose Photos Frame TV. Anywhere, any time: they reach the TV when you're home.");
    }

    /** Opened from the app icon or a notification: what is waiting, and Send now. */
    private void about() {
        boolean on = Tv.saved(this) != null;
        int waiting = Queue.count(this), albums = Queue.links(this).size();
        if (!on) {
            message("Not connected yet", "On the TV press ▲ and choose YouTube corner. Scan the code with this phone, "
                    + "then tap “Connect this phone” under Send photos from Google Photos.");
            return;
        }
        if (waiting == 0 && albums > 0) {
            box.addView(text(albums + (albums == 1 ? " album link is" : " album links are") + " waiting for the TV", 22, INK, true));
            box.addView(button("Send now", v -> { startForegroundService(new Intent(this, SendService.class).setAction(SendService.SEND_NOW)); finish(); }));
            return;
        }
        if (waiting == 0) {
            message("Ready", "In Google Photos select photos, tap Share and choose Photos Frame TV. You can do it anywhere; "
                    + "they go to the TV by themselves when this phone is home and the TV is on.");
            return;
        }
        box.addView(text(waiting + (waiting == 1 ? " photo is" : " photos are") + " waiting for the TV", 22, INK, true));
        TextView t = text(String.format(java.util.Locale.US, "%.0f MB on this phone until they are sent. They go by themselves "
                + "on the home Wi-Fi with the TV on (Samsung may wait a few minutes).", Queue.bytes(this) / 1048576.0), 16, SOFT, false);
        t.setPadding(0, dp(10), 0, 0);
        box.addView(t);
        box.addView(button("Send now", v -> {
            Intent s = new Intent(this, SendService.class).setAction(SendService.SEND_NOW);
            startForegroundService(s);
            finish();
        }));
    }

    private void message(String title, String body) {
        box.addView(text(title, 22, INK, true));
        TextView t = text(body, 16, SOFT, false);
        t.setPadding(0, dp(10), 0, 0);
        box.addView(t);
        box.addView(button("OK", v -> finish()));
    }

    /** Where the photos go: by date, a new album, or one of the TV's albums (fetched from the TV). */
    private void chooser() {
        box.addView(text(uris.size() + (uris.size() == 1 ? " photo" : " photos") + " for the TV", 22, INK, true));
        TextView sub = text("Where should they go?", 15, SOFT, false);
        sub.setPadding(0, dp(6), 0, dp(6));
        box.addView(sub);
        where = new RadioGroup(this);
        where.addView(radio(1, "By date (the TV makes trips)"));
        where.addView(radio(2, "New album"));
        box.addView(where);
        newName = new EditText(this);
        newName.setHint("New album's name, e.g. Egypt 2025");
        newName.setTextColor(INK);
        newName.setHintTextColor(SOFT);
        newName.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        newName.setVisibility(View.GONE);
        box.addView(newName);
        where.setOnCheckedChangeListener((g, id) -> {
            newName.setVisibility(id == 2 ? View.VISIBLE : View.GONE);
            if (id == 2) newName.requestFocus();
        });
        // The TV's albums as last seen (sharing works away from home, so no waiting for the TV here).
        try {
            JSONArray a = new JSONArray(Tv.cachedAlbums(this));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                keys.add(o.getString("key"));
                labels.add(o.getString("name"));
                where.addView(radio(100 + i, "Add to " + o.getString("name") + "  ·  " + o.getInt("count") + " photos"));
            }
        } catch (Exception ignored) { }
        where.check(1);
        box.addView(button("Add", v -> start()));
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != 0)
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);   // to say when they arrive
    }

    private void start() {
        int id = where.getCheckedRadioButtonId();
        String name = "", key = "", label = "";
        if (id == 2) {
            name = newName.getText().toString().trim();
            if (name.isEmpty()) { newName.setError("Type a name"); return; }
        } else if (id >= 100) { key = keys.get(id - 100); label = labels.get(id - 100); }
        Intent s = new Intent(this, SendService.class).setAction(SendService.ADD);
        ClipData clip = ClipData.newRawUri("photos", uris.get(0));
        for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
        s.setClipData(clip);
        s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        s.putExtra(SendService.EXTRA_ALBUM_NAME, name);
        s.putExtra(SendService.EXTRA_ALBUM_KEY, key);
        s.putExtra(SendService.EXTRA_ALBUM_LABEL, label);
        try {
            startForegroundService(s);
        } catch (SecurityException e) {   // the sharing app didn't let us read them
            box.removeAllViews();
            message("Couldn't get these photos", "The app that shared them didn't allow it. Try sharing from Google Photos.");
            return;
        }
        android.widget.Toast.makeText(this, "Added. They go to the TV when you're home.", android.widget.Toast.LENGTH_LONG).show();
        finish();
    }

    private RadioButton radio(int id, String label) {
        RadioButton r = new RadioButton(this);
        r.setId(id);
        r.setText(label);
        r.setTextColor(INK);
        r.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        r.setButtonTintList(android.content.res.ColorStateList.valueOf(GOLD));
        r.setPadding(dp(6), dp(10), 0, dp(10));
        return r;
    }

    private TextView text(String s, int sp, int color, boolean serif) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (serif) t.setTypeface(android.graphics.Typeface.SERIF);
        return t;
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(0xFF1D1A18);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(GOLD);
        bg.setCornerRadius(dp(14));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        lp.topMargin = dp(18);
        b.setLayoutParams(lp);
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(l);
        return b;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
