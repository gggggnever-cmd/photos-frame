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
    private final List<String> keys = new ArrayList<>();   // per radio id - 100: an album key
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
        if (Intent.ACTION_SEND.equals(action)) {
            Uri u = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (uris.isEmpty()) { about(); return; }
        if (Tv.saved(this) == null) {
            message("Connect this phone first", "On the TV press ▲ and choose YouTube corner. Scan the code with this phone, "
                    + "then on the page that opens tap “Connect this phone” under Send photos. Then share again.");
            return;
        }
        chooser();
    }

    /** photosframe://connect?tv=http://192.168.0.x:8081&k=KEY */
    private void connect(Uri u) {
        String tv = u.getQueryParameter("tv"), k = u.getQueryParameter("k");
        if (tv == null || k == null || !tv.startsWith("http://")) { message("That link didn't work", "Open the phone remote page again and tap Connect."); return; }
        Tv.save(this, tv, k);
        message("Connected to the TV ✔", "Now in Google Photos select photos, tap Share and choose Photos Frame TV.");
    }

    private void about() {
        boolean on = Tv.saved(this) != null;
        message(on ? "Ready to send photos" : "Not connected yet", on
                ? "In Google Photos select photos (as many as you like), tap Share, then choose Photos Frame TV."
                : "On the TV press ▲ and choose YouTube corner. Scan the code with this phone, then tap “Connect this phone”.");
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
        TextView loading = text("Getting the TV's albums…", 13, SOFT, false);
        box.addView(loading);
        where.setOnCheckedChangeListener((g, id) -> {
            newName.setVisibility(id == 2 ? View.VISIBLE : View.GONE);
            if (id == 2) newName.requestFocus();
        });
        where.check(1);
        Button send = button("Send to the TV", v -> start());
        box.addView(send);

        new Thread(() -> {
            String json = null;
            try { json = Tv.saved(this).get("/takeout/albums", 10000); } catch (Exception ignored) { }
            final String j = json;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (j == null) { loading.setText("Can't reach the TV right now. Is it on, and is this phone on the home Wi-Fi? You can still send; it tries again."); return; }
                box.removeView(loading);
                try {
                    JSONArray a = new JSONArray(j);
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.getJSONObject(i);
                        keys.add(o.getString("key"));
                        where.addView(radio(100 + i, "Add to " + o.getString("name") + "  ·  " + o.getInt("count") + " photos"));
                    }
                } catch (Exception ignored) { }
            });
        }).start();
    }

    private void start() {
        int id = where.getCheckedRadioButtonId();
        String name = "", key = "";
        if (id == 2) {
            name = newName.getText().toString().trim();
            if (name.isEmpty()) { newName.setError("Type a name"); return; }
        } else if (id >= 100) key = keys.get(id - 100);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != 0)
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);   // for the progress line
        Intent s = new Intent(this, SendService.class);
        ClipData clip = ClipData.newRawUri("photos", uris.get(0));
        for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
        s.setClipData(clip);
        s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        s.putExtra(SendService.EXTRA_ALBUM_NAME, name);
        s.putExtra(SendService.EXTRA_ALBUM_KEY, key);
        startForegroundService(s);
        box.removeAllViews();
        message("Sending " + uris.size() + (uris.size() == 1 ? " photo" : " photos"),
                "You can leave this screen. Progress shows in the notifications; the photos appear on the TV as they arrive.");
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
