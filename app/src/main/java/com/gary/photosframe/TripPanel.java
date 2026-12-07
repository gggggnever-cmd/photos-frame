package com.gary.photosframe;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings → Albums to play: date trips and membership albums in one list (the owner thinks of them all as
 * albums, 2026-11-22). "All albums" or any number ticked (mixed together).
 * ▲▼ move, OK ticks/unticks, hold OK offers Rename or Delete (delete asks again, then deletes the album's photos
 * from the TV to free space: asked 2026-12-06), Back saves and closes.
 * Ones cleared to make room are listed greyed as "removed to make room" (pick them again to bring them back).
 * The choice is saved as "start~end" for a date trip and "album:<id>" for an album, joined by ";".
 */
final class TripPanel extends LinearLayout {
    interface Host {
        List<String[]> tripRows();          // {start, end, label, count, "gone"|"", key, "album"|"trip"}
        void tripsChosen(String chosen);    // "start~end;album:<id>;..." or "" for all
        void renameTrip(String key, String currentLabel);
        void deleteTrip(String key, String label, Runnable after);   // deletes it and its photos, then after()
        void closeTrips();
    }

    private final Host host;
    private final LinearLayout list;
    private final ScrollView scroll;
    private final List<LinearLayout> rows = new ArrayList<>();
    private final List<TextView> ticks = new ArrayList<>();
    private List<String[]> trips = new ArrayList<>();
    private final List<Boolean> chosen = new ArrayList<>();
    private int focus;

    // Hold OK on an album: a small choice in place of the list. MENU: Rename / Delete / Cancel; SURE: Delete / Keep it.
    private static final int LIST = 0, MENU = 1, SURE = 2;
    private int mode = LIST, choice;
    private final LinearLayout actions;
    private final TextView question;
    private final List<LinearLayout> choiceRows = new ArrayList<>();
    private final List<TextView> choiceText = new ArrayList<>();

    TripPanel(Context ctx, Host host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        setPadding(dp(28), dp(22), dp(28), dp(20));
        setBackground(Ui.card(ctx));
        addView(Ui.title(ctx, "Albums to play", Ui.TITLE));
        TextView sub = Ui.text(ctx, "Ticked albums play together.", Ui.HINT, Ui.SOFT);
        sub.setPadding(0, dp(5), 0, 0);
        addView(sub);
        addView(Ui.gap(ctx, 10));
        scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);   // rows fade out at the top and bottom: there is more to scroll to
        scroll.setFadingEdgeLength(dp(28));
        list = new LinearLayout(ctx);
        list.setOrientation(VERTICAL);
        list.setPadding(dp(8), dp(4), dp(8), dp(4));   // room for the focused row to grow without being cut off
        scroll.addView(list);
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, dp(350)));
        actions = new LinearLayout(ctx);
        actions.setOrientation(VERTICAL);
        actions.setPadding(dp(8), dp(4), dp(8), dp(4));
        question = Ui.text(ctx, "", Ui.ROW, Ui.INK);
        question.setPadding(dp(12), dp(6), dp(12), dp(14));
        actions.addView(question);
        for (int i = 0; i < 3; i++) {
            LinearLayout r = new LinearLayout(ctx);
            r.setPadding(dp(14), dp(11), dp(14), dp(11));
            TextView t = Ui.text(ctx, "", Ui.ROW, Ui.INK);
            r.addView(t);
            choiceRows.add(r);
            choiceText.add(t);
            actions.addView(r);
        }
        actions.setVisibility(GONE);
        addView(actions, new LayoutParams(LayoutParams.MATCH_PARENT, dp(350)));
        addView(Ui.gap(ctx, 12));
        addView(Ui.keys(ctx, "▲▼", "Move", "OK", "Tick", "Hold OK", "Rename or delete", "Back", "Done"));
    }

    int cardWidth() { return dp(620); }

    /** Every way of showing the card (open, coming back from another card) fades it in. */
    @Override public void setVisibility(int visibility) {
        boolean was = getVisibility() == VISIBLE;
        super.setVisibility(visibility);
        if (visibility == VISIBLE && !was) Ui.fadeIn(this);
    }

    boolean isOpen() { return getVisibility() == VISIBLE; }

    /** Opens with the current choice ("" = all). */
    void open(String current) {
        showList();
        trips = host.tripRows();
        chosen.clear();
        for (String[] t : trips) chosen.add(!current.isEmpty() && contains(current, t));
        build();
        focus = 0;
        setVisibility(VISIBLE);
        refresh();
    }

    /** Re-reads labels (after a rename) keeping the ticks. */
    void reload() {
        List<String[]> fresh = host.tripRows();
        List<Boolean> keep = new ArrayList<>();
        for (String[] t : fresh) {
            boolean c = false;
            for (int i = 0; i < trips.size(); i++) if (trips.get(i)[5].equals(t[5]) && chosen.get(i)) c = true;
            keep.add(c);
        }
        trips = fresh;
        chosen.clear();
        chosen.addAll(keep);
        focus = Math.min(focus, trips.size());   // a deleted album leaves one row fewer
        build();
        refresh();
    }

    boolean onKey(int code, boolean longPress) {
        if (mode != LIST) return onChoiceKey(code, longPress);
        int n = trips.size() + 1;   // row 0 = All albums
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: focus = Math.max(0, focus - 1); break;
            case KeyEvent.KEYCODE_DPAD_DOWN: focus = Math.min(n - 1, focus + 1); break;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
                if (focus == 0) {
                    for (int i = 0; i < chosen.size(); i++) chosen.set(i, false);
                } else if (longPress) {
                    showChoice(MENU);
                    return true;
                } else if (!"gone".equals(trips.get(focus - 1)[4])) {
                    chosen.set(focus - 1, !chosen.get(focus - 1));
                }
                break;
            case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_MENU:
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < trips.size(); i++)
                    if (chosen.get(i)) sb.append(sb.length() == 0 ? "" : ";").append(trips.get(i)[5]);
                host.tripsChosen(sb.toString());
                host.closeTrips();
                return true;
        }
        refresh();
        return true;
    }

    /** The focused album's row: {start, end, label, count, gone, key, kind}. */
    private String[] focused() { return trips.get(focus - 1); }

    private void showList() {
        mode = LIST;
        actions.setVisibility(GONE);
        scroll.setVisibility(VISIBLE);
    }

    private void showChoice(int m) {
        mode = m;
        String[] t = focused();
        String name = "“" + t[2].replace("  ·  ", " · ") + "”";
        boolean gone = "gone".equals(t[4]);
        String[] labels;
        if (m == MENU) {
            question.setText(name);
            labels = new String[]{"Rename", gone ? "Delete from this list" : "Delete album and its photos", "Cancel"};
            choice = 0;
        } else {
            question.setText(gone ? "Take " + name + " off this list? Its photos are already gone from the TV."
                    : "Delete " + name + "? Its " + t[3] + " photos are deleted from the TV to free space. This can't be undone.");
            labels = new String[]{"Delete", "Keep it", ""};
            choice = 1;   // the safe answer is where the remote starts
        }
        for (int i = 0; i < 3; i++) {
            choiceText.get(i).setText(labels[i]);
            choiceRows.get(i).setVisibility(labels[i].isEmpty() ? GONE : VISIBLE);
        }
        scroll.setVisibility(GONE);
        actions.setVisibility(VISIBLE);
        refreshChoice();
    }

    private boolean onChoiceKey(int code, boolean longPress) {
        int last = mode == MENU ? 2 : 1;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: choice = Math.max(0, choice - 1); break;
            case KeyEvent.KEYCODE_DPAD_DOWN: choice = Math.min(last, choice + 1); break;
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
                if (longPress) return true;   // the hold that opened this card
                String[] t = focused();
                if (mode == MENU && choice == 0) { showList(); host.renameTrip(t[5], t[2]); return true; }
                if (mode == MENU && choice == 1) { showChoice(SURE); return true; }
                if (mode == SURE && choice == 0) {
                    showList();
                    host.deleteTrip(t[5], t[2], this::reload);
                    return true;
                }
                showList();
                refresh();
                return true;
            case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_MENU:
                showList();
                refresh();
                return true;
        }
        refreshChoice();
        return true;
    }

    private void refreshChoice() {
        for (int i = 0; i < choiceRows.size(); i++) {
            Ui.focus(choiceRows.get(i), i == choice);
            choiceText.get(i).setTextColor(i == choice ? (mode == SURE && i == 0 ? 0xFFE07A6A : Ui.ACCENT) : Ui.INK);
        }
    }

    /** Albums match by id; date trips by overlapping dates, so a trip that grew still counts as ticked. */
    private static boolean contains(String chosen, String[] row) {
        String id = AlbumStore.albumId(row[5]);
        return id != null ? AlbumStore.chosenAlbum(chosen, id) : AlbumStore.chosenRange(chosen, row[0], row[1]);
    }

    private void build() {
        list.removeAllViews();
        rows.clear();
        ticks.clear();
        addRow("All albums", "", false);
        for (String[] t : trips) addRow(t[2], "gone".equals(t[4]) ? "removed to make room" : t[3] + " photos", "gone".equals(t[4]));
    }

    private void addRow(String label, String info, boolean gone) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(9), dp(14), dp(9));
        TextView tick = Ui.text(getContext(), "", 13, Ui.DARK);
        tick.setGravity(Gravity.CENTER);
        tick.setTypeface(Typeface.SANS_SERIF, Typeface.BOLD);
        LayoutParams tp = new LayoutParams(dp(24), dp(24));
        tp.rightMargin = dp(14);
        row.addView(tick, tp);
        row.addView(Ui.text(getContext(), label, Ui.ROW, gone ? Ui.FAINT : Ui.INK), new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        row.addView(Ui.text(getContext(), info, 15, gone ? Ui.FAINT : Ui.SOFT));
        rows.add(row);
        ticks.add(tick);
        list.addView(row);
    }

    private void refresh() {
        boolean any = false;
        for (boolean c : chosen) any |= c;
        tick(ticks.get(0), !any);
        for (int i = 0; i < trips.size(); i++) tick(ticks.get(i + 1), chosen.get(i));
        for (int i = 0; i < rows.size(); i++) Ui.focus(rows.get(i), i == focus);
        View f = rows.get(focus);
        scroll.post(() -> scroll.smoothScrollTo(0, Math.max(0, f.getTop() - dp(120))));
    }

    /** A round tick box: filled, with a tick, when on; an empty ring when off. */
    private void tick(TextView box, boolean on) {
        box.setText(on ? "✓" : "");
        GradientDrawable d = Ui.shape(getContext(), on ? Ui.ACCENT : 0x00000000, 12);
        if (!on) d.setStroke(Math.max(2, dp(1)), Ui.FAINT);
        box.setBackground(d);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
